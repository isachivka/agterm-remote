package agentkey_test

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/isachivka/agterm-remote/bridge/internal/agentkey"
)

func add(t *testing.T, s *agentkey.Store, name string, opt agentkey.Options) string {
	t.Helper()
	if opt.CwdRoot == "" {
		opt.CwdRoot = t.TempDir()
	}
	plain, _, err := s.Add(name, opt, time.Now())
	if err != nil {
		t.Fatal(err)
	}
	return plain
}

func TestAnIssuedKeyAuthenticatesAsItsOwnName(t *testing.T) {
	s := agentkey.Open(t.TempDir())
	a := add(t, s, "hermes", agentkey.Options{})
	b := add(t, s, "script", agentkey.Options{Scope: agentkey.ScopeAll})

	if !strings.HasPrefix(a, agentkey.Prefix) {
		t.Fatalf("key %q lacks the prefix", a)
	}
	got, ok := s.Authenticate(a)
	if !ok || got.Name != "hermes" || got.Scope != agentkey.ScopeOwn {
		t.Fatalf("hermes key authenticated as %+v, %v", got, ok)
	}
	got, ok = s.Authenticate(b)
	if !ok || got.Name != "script" || got.Scope != agentkey.ScopeAll {
		t.Fatalf("script key authenticated as %+v, %v", got, ok)
	}
	if got.AgentCommand != agentkey.DefaultAgentCommand {
		t.Errorf("agent command defaulted to %q", got.AgentCommand)
	}
}

func TestWrongMissingAndMangledKeysAreRefused(t *testing.T) {
	s := agentkey.Open(t.TempDir())
	plain := add(t, s, "hermes", agentkey.Options{})
	for _, presented := range []string{
		"", plain[:len(plain)-1], plain + "x", strings.TrimPrefix(plain, agentkey.Prefix),
		agentkey.Prefix + strings.Repeat("A", 43), strings.Repeat("x", 4096),
	} {
		if k, ok := s.Authenticate(presented); ok {
			t.Errorf("%q authenticated as %q", presented, k.Name)
		}
	}
}

func TestTheFileHoldsAHashNeverTheKeyAndIsOwnerOnly(t *testing.T) {
	dir := t.TempDir()
	s := agentkey.Open(dir)
	plain := add(t, s, "hermes", agentkey.Options{})

	raw, err := os.ReadFile(filepath.Join(dir, agentkey.FileName))
	if err != nil {
		t.Fatal(err)
	}
	secret := strings.TrimPrefix(plain, agentkey.Prefix)
	if strings.Contains(string(raw), secret) {
		t.Fatal("the key file contains the key")
	}
	info, err := os.Stat(filepath.Join(dir, agentkey.FileName))
	if err != nil {
		t.Fatal(err)
	}
	if info.Mode().Perm() != 0o600 {
		t.Errorf("key file mode %v, want 0600", info.Mode().Perm())
	}
}

// The CLI and the running bridge are different processes holding different Store values over one
// file. A revoke by one must be seen by the other on its very next check, with no restart.
func TestARevokeTakesEffectOnTheNextCheckInAnotherProcess(t *testing.T) {
	dir := t.TempDir()
	bridge := agentkey.Open(dir)
	cli := agentkey.Open(dir)
	plain := add(t, cli, "hermes", agentkey.Options{})
	keep := add(t, cli, "other", agentkey.Options{})

	if _, ok := bridge.Authenticate(plain); !ok {
		t.Fatal("a fresh key was not accepted by the other store")
	}
	if err := cli.Revoke("hermes"); err != nil {
		t.Fatal(err)
	}
	if _, ok := bridge.Authenticate(plain); ok {
		t.Fatal("a revoked key was still accepted")
	}
	if _, ok := bridge.Authenticate(keep); !ok {
		t.Fatal("revoking one key took another with it")
	}
	if err := cli.Revoke("hermes"); err != agentkey.ErrUnknown {
		t.Errorf("revoking twice answered %v", err)
	}
}

func TestAddRefusesWhatItCannotStoreSafely(t *testing.T) {
	s := agentkey.Open(t.TempDir())
	root := t.TempDir()
	add(t, s, "hermes", agentkey.Options{CwdRoot: root})
	cases := map[string]struct {
		name string
		opt  agentkey.Options
	}{
		"duplicate name":     {"hermes", agentkey.Options{CwdRoot: root}},
		"bad name":           {"Hermes Agent", agentkey.Options{CwdRoot: root}},
		"bad scope":          {"a", agentkey.Options{CwdRoot: root, Scope: "root"}},
		"relative root":      {"b", agentkey.Options{CwdRoot: "relative"}},
		"missing root":       {"c", agentkey.Options{CwdRoot: filepath.Join(root, "nope")}},
		"quote in command":   {"d", agentkey.Options{CwdRoot: root, AgentCommand: "claude 'x'"}},
		"newline in command": {"e", agentkey.Options{CwdRoot: root, AgentCommand: "claude\nrm"}},
	}
	for label, c := range cases {
		if _, _, err := s.Add(c.name, c.opt, time.Now()); err == nil {
			t.Errorf("%s: accepted", label)
		}
	}
}

func TestAnUnreadableKeyFileAuthenticatesNobody(t *testing.T) {
	dir := t.TempDir()
	s := agentkey.Open(dir)
	plain := add(t, s, "hermes", agentkey.Options{})
	if err := os.WriteFile(filepath.Join(dir, agentkey.FileName), []byte("{not json"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, ok := s.Authenticate(plain); ok {
		t.Fatal("a corrupt key file authenticated a key")
	}
}
