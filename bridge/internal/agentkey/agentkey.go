// Package agentkey holds the API keys the agent door accepts: one per client, revocable, stored
// hashed.
//
// # What a key is, and what it is not
//
// A key authorises a program the owner chose - a home assistant, a script - to drive agterm on this
// Mac through the agent door (internal/agentdoor). **It is remote code execution as the owner**, so
// the rules here are the ones a password file would have, plus the ones a pinned phone does not need:
//
//   - **One key per client, named.** Every call is logged with the key's name, and revoking one client
//     leaves the others working.
//   - **Stored hashed.** The file holds SHA-256 of the key, never the key. The key is 32 bytes from
//     crypto/rand, so a fast hash is the right one: there is no dictionary to slow down, and a slow
//     KDF on every request would only cost the owner's laptop CPU.
//   - **Compared in constant time**, against every entry, so how long a refusal takes says nothing
//     about which bytes were right.
//   - **Read on every authentication.** Revoking is deleting a line from a file, and it takes effect
//     on the next request, without a restart. The file is a few hundred bytes.
//   - **Printed once.** `Add` returns the plaintext to its caller, the CLI shows it, and nothing can
//     show it again. A lost key is revoked and reissued.
//
// The pinned-mTLS phone path does not read this file and cannot be reached with a key - the two
// doors are different listeners. See internal/agentdoor for why.
package agentkey

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"sync"
	"time"
)

// FileName is the key file inside the bridge's state directory.
const FileName = "agent-keys.json"

// Prefix marks a key as this bridge's, so one pasted into the wrong config is recognisable - and so a
// secret scanner can be taught its shape.
const Prefix = "agtr_"

// Scopes. Own is the default and the one to prefer.
const (
	// ScopeOwn lets a key see and drive only the sessions it created itself.
	ScopeOwn = "own"
	// ScopeAll lets a key also list, read and type into the owner's other sessions. Closing stays
	// limited to sessions the key created, whatever the scope.
	ScopeAll = "all"
)

// DefaultAgentCommand is what start_agent runs when the owner did not say otherwise.
const DefaultAgentCommand = "claude"

// Key is one client's entry. Hash is the only trace of the secret.
type Key struct {
	Name    string    `json:"name"`
	Hash    string    `json:"hash"`
	Created time.Time `json:"created"`
	// Scope is ScopeOwn or ScopeAll.
	Scope string `json:"scope"`
	// CwdRoot confines every directory the key may start a session in.
	CwdRoot string `json:"cwd_root"`
	// AgentCommand is what start_agent runs. The OWNER's choice, made here; the caller of the door
	// cannot name a command.
	AgentCommand string `json:"agent_command"`
	// Workspace is the agterm workspace name this key's sessions are filed under.
	Workspace string `json:"workspace"`
}

// Options are what the owner decides when issuing a key.
type Options struct {
	Scope        string
	CwdRoot      string
	AgentCommand string
	Workspace    string
}

type file struct {
	Keys []Key `json:"keys"`
}

// Store is the key file. Safe for concurrent use within one process; the CLI and the running bridge
// are separate processes and coordinate through the atomic rename alone, which is enough for a file
// a person edits a few times a year.
type Store struct {
	path string
	mu   sync.Mutex
}

// Open names the key file in stateDir. Nothing is read or created until it is needed: a bridge with
// no key file simply accepts no key.
func Open(stateDir string) *Store {
	return &Store{path: filepath.Join(stateDir, FileName)}
}

// Path is where the keys live.
func (s *Store) Path() string { return s.path }

var nameShape = regexp.MustCompile(`^[a-z0-9][a-z0-9_-]{0,31}$`)

// ErrUnknown is a revoke of a name that is not there.
var ErrUnknown = errors.New("no key by that name")

// Add issues a key and returns its plaintext. The only time the plaintext exists outside the client.
func (s *Store) Add(name string, opt Options, now time.Time) (string, Key, error) {
	if !nameShape.MatchString(name) {
		return "", Key{}, errors.New("a key name is 1-32 characters of a-z, 0-9, - and _, starting with a letter or digit")
	}
	if opt.Scope == "" {
		opt.Scope = ScopeOwn
	}
	if opt.Scope != ScopeOwn && opt.Scope != ScopeAll {
		return "", Key{}, fmt.Errorf("scope must be %q or %q", ScopeOwn, ScopeAll)
	}
	if opt.CwdRoot == "" || !filepath.IsAbs(opt.CwdRoot) {
		return "", Key{}, errors.New("the cwd root must be an absolute directory")
	}
	root, err := filepath.EvalSymlinks(filepath.Clean(opt.CwdRoot))
	if err != nil {
		return "", Key{}, fmt.Errorf("the cwd root: %w", err)
	}
	if info, err := os.Stat(root); err != nil || !info.IsDir() {
		return "", Key{}, errors.New("the cwd root is not a directory")
	}
	if strings.TrimSpace(opt.AgentCommand) == "" {
		opt.AgentCommand = DefaultAgentCommand
	}
	// One line, and no single quote: the door runs it as `zsh -lc '<command>'`, and refusing the one
	// character that would need escaping is simpler to check than an escape is to get right.
	if strings.ContainsAny(opt.AgentCommand, "'\x00\n\r") {
		return "", Key{}, errors.New("the agent command must be one line with no single quote")
	}
	if opt.Workspace == "" {
		opt.Workspace = "agents"
	}

	secret := make([]byte, 32)
	if _, err := rand.Read(secret); err != nil {
		return "", Key{}, err
	}
	plain := Prefix + base64.RawURLEncoding.EncodeToString(secret)
	k := Key{
		Name: name, Hash: hash(plain), Created: now.UTC().Truncate(time.Second),
		Scope: opt.Scope, CwdRoot: root, AgentCommand: strings.TrimSpace(opt.AgentCommand),
		Workspace: opt.Workspace,
	}

	s.mu.Lock()
	defer s.mu.Unlock()
	f, err := s.read()
	if err != nil {
		return "", Key{}, err
	}
	for _, existing := range f.Keys {
		if existing.Name == name {
			return "", Key{}, fmt.Errorf("a key named %q exists; revoke it first", name)
		}
	}
	f.Keys = append(f.Keys, k)
	if err := s.write(f); err != nil {
		return "", Key{}, err
	}
	return plain, k, nil
}

// Revoke removes a key. The next request carrying it is refused.
func (s *Store) Revoke(name string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	f, err := s.read()
	if err != nil {
		return err
	}
	kept := f.Keys[:0]
	found := false
	for _, k := range f.Keys {
		if k.Name == name {
			found = true
			continue
		}
		kept = append(kept, k)
	}
	if !found {
		return ErrUnknown
	}
	f.Keys = kept
	return s.write(f)
}

// List returns every key, sorted by name. Hashes included; they are not secrets.
func (s *Store) List() ([]Key, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	f, err := s.read()
	if err != nil {
		return nil, err
	}
	sort.Slice(f.Keys, func(i, j int) bool { return f.Keys[i].Name < f.Keys[j].Name })
	return f.Keys, nil
}

// Authenticate returns the key a presented secret belongs to.
//
// Every entry is compared, and with crypto/subtle, so the time taken does not depend on where - or
// whether - a match is. A key file that cannot be read authenticates nobody.
func (s *Store) Authenticate(presented string) (Key, bool) {
	if !strings.HasPrefix(presented, Prefix) || len(presented) > 128 {
		return Key{}, false
	}
	keys, err := s.List()
	if err != nil {
		return Key{}, false
	}
	want := sha256.Sum256([]byte(presented))
	var (
		match Key
		found int
	)
	for _, k := range keys {
		stored, err := hex.DecodeString(k.Hash)
		if err != nil || len(stored) != sha256.Size {
			continue
		}
		if subtle.ConstantTimeCompare(stored, want[:]) == 1 {
			match = k
			found++
		}
	}
	return match, found == 1
}

func hash(plain string) string {
	sum := sha256.Sum256([]byte(plain))
	return hex.EncodeToString(sum[:])
}

func (s *Store) read() (file, error) {
	raw, err := os.ReadFile(s.path)
	if errors.Is(err, fs.ErrNotExist) {
		return file{}, nil
	}
	if err != nil {
		return file{}, fmt.Errorf("agent keys: %w", err)
	}
	var f file
	if err := json.Unmarshal(raw, &f); err != nil {
		return file{}, fmt.Errorf("agent keys: %s is not valid: %w", FileName, err)
	}
	return f, nil
}

// write installs the file atomically at 0600: a reader sees the old list or the new one, never half.
func (s *Store) write(f file) error {
	if f.Keys == nil {
		f.Keys = []Key{}
	}
	raw, err := json.MarshalIndent(f, "", "  ")
	if err != nil {
		return err
	}
	dir := filepath.Dir(s.path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, FileName+".tmp-*")
	if err != nil {
		return err
	}
	defer func() { _ = os.Remove(tmp.Name()) }()
	if err := tmp.Chmod(0o600); err != nil {
		_ = tmp.Close()
		return err
	}
	if _, err := tmp.Write(append(raw, '\n')); err != nil {
		_ = tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmp.Name(), s.path)
}
