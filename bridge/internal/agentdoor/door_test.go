package agentdoor

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/isachivka/agterm-remote/bridge/internal/agentkey"
	"github.com/isachivka/agterm-remote/bridge/internal/agterm"
	"github.com/isachivka/agterm-remote/bridge/internal/api"
)

const (
	goodKey   = "agtr_good"
	allKey    = "agtr_all"
	foreignID = "11111111-2222-3333-4444-555555555555"
	newID     = "AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE"
)

type fakeKeys struct{ byKey map[string]agentkey.Key }

func (f fakeKeys) Authenticate(p string) (agentkey.Key, bool) {
	k, ok := f.byKey[p]
	return k, ok
}

// fakeTerminal holds a tree; a created session joins it, and after `appearAfter` tree reads its
// foreground becomes `foreground`.
type fakeTerminal struct {
	mu          sync.Mutex
	created     []agterm.AgentSession
	treeReads   int
	appearAfter int
	foreground  []string
	createErr   error
}

func (f *fakeTerminal) Tree(context.Context) (*agterm.Tree, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.treeReads++
	sessions := []agterm.Session{{ID: foreignID, Name: "owner's work", Status: "active", Cwd: "/elsewhere"}}
	if len(f.created) > 0 {
		s := agterm.Session{ID: newID, Name: "agent"}
		if f.treeReads > f.appearAfter {
			s.Foreground = f.foreground
		}
		sessions = append(sessions, s)
	}
	return &agterm.Tree{Workspaces: []agterm.Workspace{{ID: "w", Name: "main", Sessions: sessions}}}, nil
}

func (f *fakeTerminal) NewAgentSession(_ context.Context, s agterm.AgentSession) (string, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.createErr != nil {
		return "", f.createErr
	}
	f.created = append(f.created, s)
	return newID, nil
}

type fakeBridge struct {
	mu     sync.Mutex
	reqs   []api.Request
	screen string
}

func (b *fakeBridge) Handle(_ context.Context, req api.Request) api.Response {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.reqs = append(b.reqs, req)
	switch req.Verb {
	case api.VerbScreen:
		text := b.screen
		return api.Response{OK: true, Text: &text}
	default:
		return api.Response{OK: true}
	}
}

func (b *fakeBridge) typed() []api.Request {
	b.mu.Lock()
	defer b.mu.Unlock()
	var out []api.Request
	for _, r := range b.reqs {
		if r.Verb == api.VerbType {
			out = append(out, r)
		}
	}
	return out
}

type rig struct {
	door     *Door
	terminal *fakeTerminal
	bridge   *fakeBridge
	root     string
	logs     *[]string
	server   *httptest.Server
}

func newRig(t *testing.T) *rig {
	t.Helper()
	root, err := filepath.EvalSymlinks(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	keys := fakeKeys{byKey: map[string]agentkey.Key{
		goodKey: {Name: "hermes", Scope: agentkey.ScopeOwn, CwdRoot: root, AgentCommand: "claude --flag", Workspace: "hermes"},
		allKey:  {Name: "wide", Scope: agentkey.ScopeAll, CwdRoot: root, AgentCommand: "claude", Workspace: "wide"},
	}}
	term := &fakeTerminal{foreground: []string{"claude", "--flag"}}
	br := &fakeBridge{screen: "welcome to the agent"}
	d := New(keys, term, br, t.TempDir(), "test")
	var logs []string
	var mu sync.Mutex
	d.logf = func(format string, args ...any) {
		mu.Lock()
		defer mu.Unlock()
		logs = append(logs, fmt.Sprintf(format, args...))
	}
	d.sleep = func(context.Context, time.Duration) error { return nil }
	clock := time.Unix(1_800_000_000, 0)
	d.now = func() time.Time { clock = clock.Add(time.Second); return clock }
	srv := httptest.NewServer(d)
	t.Cleanup(srv.Close)
	return &rig{door: d, terminal: term, bridge: br, root: root, logs: &logs, server: srv}
}

func (r *rig) post(t *testing.T, key string, body string, header ...string) *http.Response {
	t.Helper()
	req, err := http.NewRequest(http.MethodPost, r.server.URL+Path, strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	if key != "" {
		req.Header.Set("Authorization", "Bearer "+key)
	}
	req.Header.Set("Content-Type", "application/json")
	for i := 0; i+1 < len(header); i += 2 {
		req.Header.Set(header[i], header[i+1])
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { resp.Body.Close() })
	return resp
}

type toolReply struct {
	Result struct {
		Content []struct {
			Text string `json:"text"`
		} `json:"content"`
		IsError           bool           `json:"isError"`
		StructuredContent map[string]any `json:"structuredContent"`
		Tools             []tool         `json:"tools"`
		ProtocolVersion   string         `json:"protocolVersion"`
	} `json:"result"`
	Error *rpcError `json:"error"`
}

func (r *rig) callTool(t *testing.T, key, name string, args any) toolReply {
	t.Helper()
	raw, _ := json.Marshal(map[string]any{
		"jsonrpc": "2.0", "id": 7, "method": "tools/call",
		"params": map[string]any{"name": name, "arguments": args},
	})
	resp := r.post(t, key, string(raw))
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("%s: status %d", name, resp.StatusCode)
	}
	var out toolReply
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
		t.Fatal(err)
	}
	return out
}

func (tr toolReply) text() string {
	if len(tr.Result.Content) == 0 {
		return ""
	}
	return tr.Result.Content[0].Text
}

// **An unauthenticated caller reaches nothing and learns nothing.** Same answer on every path and
// method, no body, no agterm round trip, and no per-request log line.
func TestWithoutAValidKeyEveryRequestIsTheSame401(t *testing.T) {
	r := newRig(t)
	for _, key := range []string{"", "agtr_wrong", "Basic abc"} {
		for _, path := range []string{Path, "/", "/other"} {
			for _, method := range []string{http.MethodPost, http.MethodGet, http.MethodDelete} {
				req, _ := http.NewRequest(method, r.server.URL+path, strings.NewReader(`{"jsonrpc":"2.0","id":1,"method":"tools/list"}`))
				if key != "" {
					req.Header.Set("Authorization", "Bearer "+key)
				}
				resp, err := http.DefaultClient.Do(req)
				if err != nil {
					t.Fatal(err)
				}
				var body bytes.Buffer
				_, _ = body.ReadFrom(resp.Body)
				resp.Body.Close()
				if resp.StatusCode != http.StatusUnauthorized || body.Len() != 0 {
					t.Errorf("%s %s key=%q: %d %q", method, path, key, resp.StatusCode, body.String())
				}
			}
		}
	}
	if len(r.terminal.created) != 0 || r.terminal.treeReads != 0 || len(r.bridge.reqs) != 0 {
		t.Error("an unauthenticated request reached agterm")
	}
	if len(*r.logs) > 1 {
		t.Errorf("refusals were logged per request: %d lines", len(*r.logs))
	}
}

func TestABrowserOriginIsRefusedEvenWithAKey(t *testing.T) {
	r := newRig(t)
	resp := r.post(t, goodKey, `{"jsonrpc":"2.0","id":1,"method":"tools/list"}`, "Origin", "http://evil.example")
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("status %d", resp.StatusCode)
	}
}

func TestGetIsNotAStream(t *testing.T) {
	r := newRig(t)
	req, _ := http.NewRequest(http.MethodGet, r.server.URL+Path, nil)
	req.Header.Set("Authorization", "Bearer "+goodKey)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusMethodNotAllowed {
		t.Fatalf("GET answered %d, want 405 (no SSE stream offered)", resp.StatusCode)
	}
}

func TestInitializeNegotiatesAndNotificationsAreAccepted(t *testing.T) {
	r := newRig(t)
	resp := r.post(t, goodKey, `{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"t","version":"1"}}}`)
	var out toolReply
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
		t.Fatal(err)
	}
	if out.Result.ProtocolVersion != "2025-03-26" {
		t.Errorf("negotiated %q", out.Result.ProtocolVersion)
	}
	resp = r.post(t, goodKey, `{"jsonrpc":"2.0","method":"notifications/initialized"}`)
	if resp.StatusCode != http.StatusAccepted {
		t.Errorf("notification answered %d", resp.StatusCode)
	}
	resp = r.post(t, goodKey, `[{"jsonrpc":"2.0","id":1,"method":"ping"}]`)
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil || out.Error == nil {
		t.Errorf("a batch was not refused: %+v %v", out, err)
	}
}

func TestToolsListIsTheClosedSet(t *testing.T) {
	r := newRig(t)
	resp := r.post(t, goodKey, `{"jsonrpc":"2.0","id":1,"method":"tools/list"}`)
	var out toolReply
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
		t.Fatal(err)
	}
	var names []string
	for _, tl := range out.Result.Tools {
		names = append(names, tl.Name)
	}
	want := "list_sessions,start_agent,create_session,send_text,read_screen,close_session"
	if strings.Join(names, ",") != want {
		t.Fatalf("tools %v", names)
	}
}

func TestStartAgentRunsTheOwnersCommandWaitsAndPastesThePrompt(t *testing.T) {
	r := newRig(t)
	r.terminal.appearAfter = 2
	dir := filepath.Join(r.root, "project")
	if err := os.Mkdir(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	prompt := "fix the flaky test\nthen open a PR"
	out := r.callTool(t, goodKey, "start_agent", map[string]any{"prompt": prompt, "cwd": dir, "name": "flaky"})
	if out.Result.IsError {
		t.Fatalf("refused: %s", out.text())
	}
	if out.Result.StructuredContent["session_id"] != newID {
		t.Errorf("reply %v", out.Result.StructuredContent)
	}
	if len(r.terminal.created) != 1 {
		t.Fatalf("created %d sessions", len(r.terminal.created))
	}
	c := r.terminal.created[0]
	if c.Cwd != dir || c.Name != "flaky" || c.Workspace != "hermes" {
		t.Errorf("created %+v", c)
	}
	if c.Command != "/bin/zsh -lc 'claude --flag'" {
		t.Errorf("command %q: the agent command must be the owner's, in a login shell", c.Command)
	}
	typed := r.bridge.typed()
	if len(typed) != 2 || typed[0].Paste != prompt || typed[1].Key != "enter" || typed[0].Session != newID {
		t.Fatalf("typed %+v", typed)
	}
	if r.terminal.treeReads <= r.terminal.appearAfter {
		t.Error("the prompt was typed before the agent was in the foreground")
	}
	logs := strings.Join(*r.logs, "\n")
	if strings.Contains(logs, "flaky test") {
		t.Error("the prompt reached the log")
	}
	if !strings.Contains(logs, "key=hermes tool=start_agent") || !strings.Contains(logs, fmt.Sprintf("prompt=%dB", len(prompt))) {
		t.Errorf("the call was not logged with who and what:\n%s", logs)
	}
	// It is now this key's session: readable without scope all.
	if out := r.callTool(t, goodKey, "read_screen", map[string]any{"session_id": strings.ToLower(newID)}); out.Result.IsError {
		t.Errorf("own session unreadable: %s", out.text())
	}
}

// **A prompt typed into a shell is a command line.** If the agent never comes up, nothing is typed.
func TestStartAgentTypesNothingWhenTheAgentNeverStarts(t *testing.T) {
	r := newRig(t)
	r.terminal.foreground = []string{"zsh"}
	r.door.readyTimeout = 10 * time.Second
	out := r.callTool(t, goodKey, "start_agent", map[string]any{"prompt": "rm -rf ~"})
	if !out.Result.IsError || !strings.Contains(out.text(), "NOT sent") {
		t.Fatalf("answer %q", out.text())
	}
	if typed := r.bridge.typed(); len(typed) != 0 {
		t.Fatalf("typed into a session whose agent never started: %+v", typed)
	}
}

func TestStartAgentRefusesABadPromptBeforeCreatingAnything(t *testing.T) {
	r := newRig(t)
	for _, prompt := range []string{"", "evil \x1b[201~ escape", strings.Repeat("x", 5000)} {
		out := r.callTool(t, goodKey, "start_agent", map[string]any{"prompt": prompt})
		if !out.Result.IsError {
			t.Errorf("prompt %q accepted", prompt)
		}
	}
	if len(r.terminal.created) != 0 {
		t.Fatal("a session was created for a prompt that could not be sent")
	}
}

func TestADirectoryOutsideTheRootIsRefused(t *testing.T) {
	r := newRig(t)
	outside := t.TempDir()
	link := filepath.Join(r.root, "escape")
	if err := os.Symlink(outside, link); err != nil {
		t.Fatal(err)
	}
	for _, cwd := range []string{outside, link, r.root + "/../", "relative", filepath.Join(r.root, "missing")} {
		out := r.callTool(t, goodKey, "create_session", map[string]any{"cwd": cwd})
		if !out.Result.IsError {
			t.Errorf("cwd %q accepted", cwd)
		}
	}
	if len(r.terminal.created) != 0 {
		t.Fatal("a session was created outside the root")
	}
	if out := r.callTool(t, goodKey, "create_session", map[string]any{}); out.Result.IsError {
		t.Fatalf("the root itself was refused: %s", out.text())
	}
	if r.terminal.created[0].Cwd != r.root || r.terminal.created[0].Command != "" {
		t.Errorf("created %+v", r.terminal.created[0])
	}
}

func TestAnOwnScopedKeySeesAndTouchesOnlyItsOwnSessions(t *testing.T) {
	r := newRig(t)
	list := r.callTool(t, goodKey, "list_sessions", map[string]any{})
	if strings.Contains(list.text(), foreignID) {
		t.Fatal("an own-scoped key listed the owner's session")
	}
	for _, call := range []struct {
		tool string
		args map[string]any
	}{
		{"read_screen", map[string]any{"session_id": foreignID}},
		{"send_text", map[string]any{"session_id": foreignID, "text": "ls", "submit": true}},
		{"close_session", map[string]any{"session_id": foreignID}},
	} {
		if out := r.callTool(t, goodKey, call.tool, call.args); !out.Result.IsError {
			t.Errorf("%s on a foreign session was allowed", call.tool)
		}
	}
	if len(r.bridge.reqs) != 0 {
		t.Fatalf("a foreign session was reached: %+v", r.bridge.reqs)
	}
}

func TestAnAllScopedKeyReadsEverythingButClosesOnlyItsOwn(t *testing.T) {
	r := newRig(t)
	list := r.callTool(t, allKey, "list_sessions", map[string]any{})
	if !strings.Contains(list.text(), foreignID) {
		t.Fatal("an all-scoped key did not list the owner's session")
	}
	if out := r.callTool(t, allKey, "read_screen", map[string]any{"session_id": foreignID, "lines": 10}); out.Result.IsError {
		t.Fatalf("read refused: %s", out.text())
	}
	if out := r.callTool(t, allKey, "close_session", map[string]any{"session_id": foreignID}); !out.Result.IsError {
		t.Fatal("an all-scoped key closed the owner's session")
	}
	for _, req := range r.bridge.reqs {
		if req.Verb == api.VerbSessionClose {
			t.Fatal("a close reached the bridge")
		}
	}
}

func TestSendTextPastesLinesThenPressesKeys(t *testing.T) {
	r := newRig(t)
	if out := r.callTool(t, goodKey, "create_session", map[string]any{}); out.Result.IsError {
		t.Fatal(out.text())
	}
	out := r.callTool(t, goodKey, "send_text", map[string]any{"session_id": newID, "text": "a\nb", "key": "escape", "submit": true})
	if out.Result.IsError {
		t.Fatal(out.text())
	}
	typed := r.bridge.typed()
	if len(typed) != 3 || typed[0].Paste != "a\nb" || typed[1].Key != "escape" || typed[2].Key != "enter" {
		t.Fatalf("typed %+v", typed)
	}
	if out := r.callTool(t, goodKey, "send_text", map[string]any{"session_id": newID, "key": "sudo"}); !out.Result.IsError {
		t.Error("an unknown key was accepted")
	}
	if out := r.callTool(t, goodKey, "send_text", map[string]any{"session_id": newID, "text": "x", "command": "y"}); !out.Result.IsError {
		t.Error("an unknown argument was accepted")
	}
	if out := r.callTool(t, goodKey, "close_session", map[string]any{"session_id": newID}); out.Result.IsError {
		t.Fatalf("own session not closable: %s", out.text())
	}
	if out := r.callTool(t, goodKey, "read_screen", map[string]any{"session_id": newID}); !out.Result.IsError {
		t.Error("a closed session stayed reachable")
	}
}

func TestAnUnknownToolIsAProtocolError(t *testing.T) {
	r := newRig(t)
	out := r.callTool(t, goodKey, "run_command", map[string]any{"cmd": "id"})
	if out.Error == nil {
		t.Fatalf("answered %+v", out)
	}
}

func TestReadScreenCollapsesTheAirBetweenTranscriptAndComposer(t *testing.T) {
	r := newRig(t)
	if out := r.callTool(t, goodKey, "create_session", map[string]any{}); out.Result.IsError {
		t.Fatal(out.text())
	}
	r.bridge.screen = "⏺ PONG\n\n\n\n\n\n\n\n❯ \n"
	out := r.callTool(t, goodKey, "read_screen", map[string]any{"session_id": newID})
	if strings.Count(out.text(), "\n\n\n") != 0 || strings.Contains(out.text(), "\x1b") || !strings.Contains(out.text(), "PONG") || !strings.Contains(out.text(), "❯") {
		t.Fatalf("screen %q", out.text())
	}
}

// Claude Code's first run in a directory asks whether to trust it. Pasting the prompt there loses it
// and the Enter after it answers the question on the owner's behalf.
func TestStartAgentStopsAtAFolderTrustQuestion(t *testing.T) {
	r := newRig(t)
	r.bridge.screen = "Do you trust the files in this folder?\n❯ 1. Yes, proceed\n  2. No, exit"
	out := r.callTool(t, goodKey, "start_agent", map[string]any{"prompt": "hello"})
	if !out.Result.IsError || !strings.Contains(out.text(), "trust") {
		t.Fatalf("answer %q", out.text())
	}
	if typed := r.bridge.typed(); len(typed) != 0 {
		t.Fatalf("typed into a trust dialog: %+v", typed)
	}
}
