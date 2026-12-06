package agentdoor

import (
	"encoding/json"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"sync"
	"time"
)

// ownedFile records which key created which session, so `own`-scoped keys can be confined to their
// own sessions across a bridge restart.
const ownedFile = "agent-sessions.json"

type ownedEntry struct {
	Key     string    `json:"key"`
	Created time.Time `json:"created"`
}

// owned is the session -> key registry. Small, and rewritten whole on every change.
type owned struct {
	path string
	mu   sync.Mutex
}

func newOwned(stateDir string) *owned {
	return &owned{path: filepath.Join(stateDir, ownedFile)}
}

func (o *owned) load() (map[string]ownedEntry, error) {
	raw, err := os.ReadFile(o.path)
	if errors.Is(err, fs.ErrNotExist) {
		return map[string]ownedEntry{}, nil
	}
	if err != nil {
		return nil, err
	}
	var m map[string]ownedEntry
	if err := json.Unmarshal(raw, &m); err != nil {
		return nil, err
	}
	if m == nil {
		m = map[string]ownedEntry{}
	}
	return m, nil
}

func (o *owned) save(m map[string]ownedEntry) error {
	raw, err := json.MarshalIndent(m, "", "  ")
	if err != nil {
		return err
	}
	dir := filepath.Dir(o.path)
	tmp, err := os.CreateTemp(dir, ownedFile+".tmp-*")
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
	return os.Rename(tmp.Name(), o.path)
}

func (o *owned) add(session, key string, now time.Time) error {
	o.mu.Lock()
	defer o.mu.Unlock()
	m, err := o.load()
	if err != nil {
		return err
	}
	m[session] = ownedEntry{Key: key, Created: now.UTC().Truncate(time.Second)}
	return o.save(m)
}

// owner returns the key that created a session, or "" when none did. An unreadable file owns
// nothing, which is the refusing direction.
func (o *owned) owner(session string) string {
	o.mu.Lock()
	defer o.mu.Unlock()
	m, err := o.load()
	if err != nil {
		return ""
	}
	return m[session].Key
}

func (o *owned) remove(session string) error {
	o.mu.Lock()
	defer o.mu.Unlock()
	m, err := o.load()
	if err != nil {
		return err
	}
	if _, ok := m[session]; !ok {
		return nil
	}
	delete(m, session)
	return o.save(m)
}

// prune forgets sessions that no longer exist, so a closed session's id cannot be inherited.
func (o *owned) prune(live map[string]bool) {
	o.mu.Lock()
	defer o.mu.Unlock()
	m, err := o.load()
	if err != nil {
		return
	}
	changed := false
	for id := range m {
		if !live[id] {
			delete(m, id)
			changed = true
		}
	}
	if changed {
		_ = o.save(m)
	}
}
