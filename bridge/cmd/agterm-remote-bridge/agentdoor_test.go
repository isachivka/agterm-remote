package main

import (
	"bytes"
	"crypto/tls"
	"encoding/json"
	"net"
	"net/http"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/isachivka/agterm-remote/bridge/internal/agterm"
	"github.com/isachivka/agterm-remote/bridge/internal/api"
)

func runKeyCommand(t *testing.T, args ...string) (string, string, int) {
	t.Helper()
	var out, errOut bytes.Buffer
	handled, code := subcommand(append([]string{"agent-key"}, args...), &out, &errOut, nil)
	if !handled {
		t.Fatal("agent-key was not handled as a subcommand")
	}
	return out.String(), errOut.String(), code
}

func freeAddr(t *testing.T) string {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := l.Addr().String()
	l.Close()
	return addr
}

// The whole path a client takes: a key issued by the CLI, the door bound on a real port, plain HTTP
// and TLS on that one port, and a revoke that bites on the next request without a restart.
func TestAnIssuedKeyOpensTheAgentDoorAndARevokeClosesIt(t *testing.T) {
	stateDir := t.TempDir()
	plain, _, code := runKeyCommand(t, "add", "hermes", "--state-dir", stateDir, "--cwd-root", t.TempDir())
	if code != 0 {
		t.Fatalf("add exited %d", code)
	}
	key := strings.TrimSpace(plain)

	listed, _, code := runKeyCommand(t, "list", "--state-dir", stateDir)
	if code != 0 || !strings.Contains(listed, "hermes") || strings.Contains(listed, key) {
		t.Fatalf("list exited %d:\n%s", code, listed)
	}

	certPath, keyPath, err := onLinkIdentity(stateDir)
	if err != nil {
		t.Fatal(err)
	}
	pair, err := tls.LoadX509KeyPair(certPath, keyPath)
	if err != nil {
		t.Fatal(err)
	}
	client := agterm.New(filepath.Join(t.TempDir(), "absent.sock"))
	addr := freeAddr(t)
	stop, err := serveAgentDoor(addr, "", stateDir, client, api.New(client, ""), &tls.Config{Certificates: []tls.Certificate{pair}})
	if err != nil {
		t.Fatal(err)
	}
	defer stop()

	ask := func(scheme, bearer string) int {
		t.Helper()
		req, _ := http.NewRequest(http.MethodPost, scheme+"://"+addr+"/mcp",
			strings.NewReader(`{"jsonrpc":"2.0","id":1,"method":"tools/list"}`))
		if bearer != "" {
			req.Header.Set("Authorization", "Bearer "+bearer)
		}
		hc := &http.Client{Timeout: 5 * time.Second, Transport: &http.Transport{
			TLSClientConfig: &tls.Config{InsecureSkipVerify: true}, // the hop certificate authenticates nothing
		}}
		resp, err := hc.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		if resp.StatusCode == http.StatusOK {
			var out struct {
				Result struct {
					Tools []json.RawMessage `json:"tools"`
				} `json:"result"`
			}
			if err := json.NewDecoder(resp.Body).Decode(&out); err != nil || len(out.Result.Tools) == 0 {
				t.Fatalf("tools/list over %s: %v %+v", scheme, err, out)
			}
		}
		return resp.StatusCode
	}

	for _, scheme := range []string{"http", "https"} {
		if got := ask(scheme, ""); got != http.StatusUnauthorized {
			t.Errorf("%s without a key: %d", scheme, got)
		}
		if got := ask(scheme, key); got != http.StatusOK {
			t.Errorf("%s with the key: %d", scheme, got)
		}
	}

	if _, _, code := runKeyCommand(t, "revoke", "hermes", "--state-dir", stateDir); code != 0 {
		t.Fatalf("revoke exited %d", code)
	}
	if got := ask("http", key); got != http.StatusUnauthorized {
		t.Errorf("a revoked key answered %d", got)
	}
}

func TestAgentKeyRefusesUsageMistakes(t *testing.T) {
	for _, args := range [][]string{
		{},
		{"add", "hermes"},
		{"add", "--state-dir", t.TempDir()},
		{"frobnicate", "--state-dir", t.TempDir()},
		{"revoke", "nobody", "--state-dir", t.TempDir()},
	} {
		if _, _, code := runKeyCommand(t, args...); code == 0 {
			t.Errorf("%v exited 0", args)
		}
	}
}

func TestTheAgentDoorRefusesAWildcardOrPublicBindAndABroadAllow(t *testing.T) {
	client := agterm.New(filepath.Join(t.TempDir(), "absent.sock"))
	for _, c := range []struct{ addr, allow string }{
		{"0.0.0.0:0", ""}, {"[::]:0", ""}, {"203.0.113.5:0", ""}, {"127.0.0.1:0", "0.0.0.0/0"},
	} {
		if stop, err := serveAgentDoor(c.addr, c.allow, t.TempDir(), client, api.New(client, ""), &tls.Config{}); err == nil {
			stop()
			t.Errorf("%s allow=%q served", c.addr, c.allow)
		}
	}
}
