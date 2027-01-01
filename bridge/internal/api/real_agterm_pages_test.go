package api

import (
	"bufio"
	"context"
	"encoding/base64"
	"encoding/json"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/isachivka/agterm-remote/bridge/internal/agterm"
	"github.com/isachivka/agterm-remote/bridge/internal/zmxhold"
)

// livePhone is the far end of a view, as the app would be.
type livePhone struct {
	t    *testing.T
	conn net.Conn
	in   *bufio.Reader
	ids  int
}

func (p *livePhone) send(v any) {
	p.t.Helper()
	line, _ := json.Marshal(v)
	_ = p.conn.SetDeadline(time.Now().Add(10 * time.Second))
	if _, err := p.conn.Write(append(line, '\n')); err != nil {
		p.t.Fatal(err)
	}
}

func (p *livePhone) await(what string, match func(map[string]any) bool) map[string]any {
	p.t.Helper()
	for {
		_ = p.conn.SetDeadline(time.Now().Add(10 * time.Second))
		line, err := agterm.ReadFrame(p.in)
		if err != nil {
			p.t.Fatalf("waiting for %s: %v", what, err)
		}
		var m map[string]any
		if json.Unmarshal(line, &m) == nil && match(m) {
			return m
		}
	}
}

func (p *livePhone) offer() map[string]any {
	p.t.Helper()
	m := p.await("a page", func(m map[string]any) bool { return m["kind"] == "page.request" })
	return m["body"].(map[string]any)
}

// ask sends one page-channel request and collects its answer: the bytes of a resource, or a reply.
func (p *livePhone) ask(page map[string]any, body map[string]any) string {
	p.t.Helper()
	p.ids++
	id := float64(p.ids)
	body["id"] = p.ids
	p.send(map[string]any{"type": "serve", "page": page["page"], "offer": page["offer"], "body": body})
	var data strings.Builder
	for {
		m := p.await("an answer", func(m map[string]any) bool {
			b, _ := m["body"].(map[string]any)
			return m["type"] == "serve" && b["id"] == id
		})
		b := m["body"].(map[string]any)
		switch b["kind"] {
		case "chunk":
			raw, _ := base64.StdEncoding.DecodeString(b["data"].(string))
			data.Write(raw)
		case "end":
			return data.String()
		case "reply":
			return b["response"].(string)
		case "failure":
			return "failure: " + b["error"].(string)
		}
	}
}

func (p *livePhone) review(page map[string]any, request string) string {
	p.t.Helper()
	return p.ask(page, map[string]any{"kind": "review", "data": base64.StdEncoding.EncodeToString([]byte(request))})
}

// Moves real reviews and pages to a pretend phone and back, against the agterm on this machine.
// Skipped unless BOS_REAL_AGTERM=1. It works in one session of its own, created in the background and
// closed at the end; it selects nothing and touches no other session.
func TestRealAgtermPages(t *testing.T) {
	if os.Getenv("BOS_REAL_AGTERM") != "1" {
		t.Skip("set BOS_REAL_AGTERM=1 to run against the live agterm")
	}
	dir := t.TempDir()
	write := func(name, text string) string {
		path := filepath.Join(dir, name)
		if err := os.WriteFile(path, []byte(text), 0o600); err != nil {
			t.Fatal(err)
		}
		return path
	}
	doc := write("doc.md", "# Live check\n\nA paragraph.\n")
	html := write("page.html", "<!doctype html><title>Live page</title>")
	ctl := func(args ...string) string {
		out, err := exec.Command("agtermctl", args...).CombinedOutput()
		if err != nil {
			t.Fatalf("agtermctl %v: %v %s", args, err, out)
		}
		return strings.TrimSpace(string(out))
	}
	session := ctl("session", "new", "--no-select", "--name", liveName, "--cwd", dir)
	defer ctl("session", "close", "--target", session)
	ctl("session", "split", "on", "--target", session)
	time.Sleep(3 * time.Second)

	client := agterm.New(agterm.DefaultSocketPath())
	h := New(client, t.TempDir())
	h.EnablePages(nil)
	kinds := []string{"ended", "ask.form", "ask.other", "page.content", "page.review"}
	open := func(pane string) (*livePhone, chan struct{}) {
		mine, theirs := net.Pipe()
		answer, done := make(chan Response, 1), make(chan struct{})
		go func() {
			defer close(done)
			h.Stream(context.Background(), Request{Session: session, Pane: pane, Kinds: kinds}, theirs,
				func(r Response) error { answer <- r; return nil })
		}()
		if r := <-answer; !r.OK {
			t.Fatalf("the %s pane was refused: %s", pane, r.Error)
		}
		return &livePhone{t: t, conn: mine, in: bufio.NewReader(mine)}, done
	}
	close := func(p *livePhone, done chan struct{}) {
		p.send(map[string]any{"type": "return"})
		go func() { _, _ = p.in.WriteTo(discard{}) }()
		<-done
		time.Sleep(time.Second)
	}
	shown := func() []Page {
		t.Helper()
		for _, s := range h.Handle(context.Background(), Request{Verb: VerbSessions}).Sessions {
			if s.ID == session {
				return s.Pages
			}
		}
		t.Fatal("the session is gone")
		return nil
	}
	size := func(pane string) zmxhold.Size {
		t.Helper()
		inv, err := client.ZmxList(context.Background())
		if err != nil {
			t.Fatal(err)
		}
		for _, e := range inv.Entries {
			if e.SessionID == session && e.Pane == pane {
				got, err := h.ptySize(int(e.LeaderPID))
				if err != nil {
					t.Fatal(err)
				}
				return zmxhold.Size{Rows: got.Rows, Cols: got.Cols}
			}
		}
		t.Fatal("no daemon")
		return zmxhold.Size{}
	}

	// A review over the whole session and a page over the right pane, both opened before any phone.
	review := exec.Command("agtermctl", "review", "open", doc, "--title", "Live review", "--target", session, "--wait", "--json")
	var answered strings.Builder
	review.Stdout = &answered
	if err := review.Start(); err != nil {
		t.Fatal(err)
	}
	ctl("session", "overlay", "open", "--html", html, "--cwd", dir, "--pane", "right", "--target", session)
	time.Sleep(1500 * time.Millisecond)
	if got := shown(); len(got) != 2 {
		t.Fatalf("pages = %+v, want the review and the page", got)
	}
	before := size("left")

	left, leftDone := open("left")
	page := left.offer()
	if _, ok := page["source"].(map[string]any)["review"]; !ok {
		t.Fatalf("the left pane was offered %v, want the review", page["source"])
	}
	// The phone tells by these ids which listed pages it has shown.
	if page["page"] != shown()[0].ID {
		t.Errorf("the page handed over is %v, the one listed %v", page["page"], shown()[0].ID)
	}
	right, rightDone := open("right")
	other := right.offer()
	if _, ok := other["source"].(map[string]any)["file"]; !ok {
		t.Fatalf("the right pane was offered %v, want the page", other["source"])
	}
	if got := right.ask(other, map[string]any{"kind": "resource", "path": html}); !strings.Contains(got, "Live page") {
		t.Fatalf("the page's file = %q", got)
	}
	// The phone covers a pane by this list, so a page must stay in it while a phone shows it.
	if got := shown(); len(got) != 2 || !got[0].Wide || got[1].Wide || got[1].Pane != "right" {
		t.Errorf("while both are on phones: %+v", got)
	}
	if got := size("left"); got != before {
		t.Errorf("a view resized the pane from %v to %v", before, got)
	}
	const edit = `{"edit":{"_0":{"note":{"_0":{"lines":{"first":3,"last":3}},"_1":"kept"}},"revision":0}}`
	// agterm takes no edit on a channel that has not read the review.
	left.ask(page, map[string]any{"kind": "resource", "path": "state"})
	if got := left.review(page, edit); !strings.Contains(got, "done") {
		t.Fatalf("the note was answered %s", got)
	}
	close(right, rightDone)
	close(left, leftDone)
	if got := shown(); len(got) != 2 {
		t.Fatalf("after giving both back: %+v", got)
	}

	// The same review under a tall fit, by the fit's own lead, and the fit keeps its size.
	inv, err := client.ZmxList(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	for _, e := range inv.Entries {
		if e.SessionID == session && e.Pane == "left" {
			path := filepath.Join(inv.SocketDir, e.Daemon)
			hold, err := zmxhold.Open(context.Background(), path, zmxhold.ProtocolV1, zmxhold.Size{Rows: 200, Cols: before.Cols})
			if err != nil {
				t.Fatal(err)
			}
			h.height.held = &heightHold{hold: hold, daemon: e.Daemon, socketPath: path, proto: zmxhold.ProtocolV1, original: before}
		}
	}
	time.Sleep(500 * time.Millisecond)
	left, leftDone = open("left")
	page = left.offer()
	var state struct {
		Draft struct {
			Revision int
			Notes    []any
		}
	}
	if err := json.Unmarshal([]byte(left.ask(page, map[string]any{"kind": "resource", "path": "state"})), &state); err != nil || len(state.Draft.Notes) != 1 {
		t.Fatalf("the note did not survive the way back: %+v %v", state, err)
	}
	close(left, leftDone)
	if got := size("left"); got.Rows != 200 {
		t.Errorf("the fit lost its height to a view: %v", got)
	}
	_ = h.height.held.hold.Release(before)
	h.height.held = nil
	time.Sleep(time.Second)

	left, leftDone = open("left")
	page = left.offer()
	left.ask(page, map[string]any{"kind": "resource", "path": "state"})
	if got := left.review(page, `{"submit":{"revision":1}}`); !strings.Contains(got, "done") {
		t.Fatalf("the submit was answered %s", got)
	}
	if err := review.Wait(); err != nil {
		t.Fatalf("the waiting command: %v", err)
	}
	if got := strings.ReplaceAll(answered.String(), " ", ""); !strings.Contains(got, `"by":"user"`) || !strings.Contains(got, "kept") {
		t.Fatalf("the waiting command read %s", answered.String())
	}
	close(left, leftDone)
}

type discard struct{}

func (discard) Write(p []byte) (int, error) { return len(p), nil }
