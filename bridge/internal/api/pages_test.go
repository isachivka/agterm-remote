package api

import (
	"context"
	"crypto/x509"
	"encoding/json"
	"net"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/isachivka/agterm-remote/bridge/internal/agterm"
	"github.com/isachivka/agterm-remote/bridge/internal/agterm/agtermtest"
	"github.com/isachivka/agterm-remote/bridge/internal/zmxhold"
	"github.com/isachivka/agterm-remote/bridge/internal/zmxhold/zmxholdtest"
)

const pagesSession = "11111111-1111-4111-8111-111111111111"

// pagesAgterm answers tree and zmx.list for one split session whose panes live in d.
func pagesAgterm(t *testing.T, d *zmxholdtest.Daemon, outdated bool) *Handler {
	t.Helper()
	_, h := pagesFake(t, d, outdated)
	return h
}

func pagesFake(t *testing.T, d *zmxholdtest.Daemon, outdated bool) (*agtermtest.Fake, *Handler) {
	t.Helper()
	fake := agtermtest.Start(t, func(req agtermtest.Request) any {
		switch req.Cmd {
		case "tree":
			return agtermtest.OK(map[string]any{"tree": json.RawMessage(`{"workspaces":[{"id":"W","sessions":[
				{"id":"` + pagesSession + `","surfaces":[{"kind":"left","paneID":"PL"},{"kind":"right","paneID":"PR"}],
				 "htmlOverlays":[{"id":"o1","review":"R"},{"id":"o2","pane":"right","file":"/x/report.html","hidden":true},{"id":"o3","replica":true,"file":"/x/y.html"}]},
				{"id":"other","reviews":[{"id":"R","title":"The plan"}]},
				{"id":"row","content":"page","htmlOverlays":[{"id":"o4","file":"/x/row.html"}]}]}]}`)})
		case "zmx.present":
			return agtermtest.OK(map[string]any{})
		case "zmx.list":
			return agtermtest.OK(map[string]any{"zmx": map[string]any{
				"endpoint": map[string]any{"socketDirectory": filepath.Dir(d.Path)},
				"entries": []map[string]any{{"sessionID": pagesSession, "pane": "left", "daemon": filepath.Base(d.Path),
					"observation": "running", "leaderPID": 1, "outdated": outdated}}}})
		}
		return agtermtest.Err("unexpected " + req.Cmd)
	})
	return fake, New(agterm.New(fake.Path), "")
}

func refusal(t *testing.T, h *Handler, req Request) string {
	t.Helper()
	conn, _ := net.Pipe()
	defer conn.Close()
	var got Response
	h.Stream(context.Background(), req, conn, func(r Response) error { got = r; return nil })
	if got.OK {
		t.Fatal("the view was granted")
	}
	return got.Error
}

func TestPagesAreAbsentUntilTurnedOn(t *testing.T) {
	h := pagesAgterm(t, zmxholdtest.StartProto(t, 1), false)
	if h.Streams(VerbPageView) {
		t.Error("the page verb is served by a bridge started without -pages")
	}
	if got := h.Handle(context.Background(), Request{Verb: VerbPageView}); got.Error != "unknown verb" {
		t.Errorf("refusal = %q, want the one every unknown verb gets", got.Error)
	}
	if raw, _ := json.Marshal(h.Handle(context.Background(), Request{Verb: VerbSessions})); strings.Contains(string(raw), "pages") {
		t.Errorf("sessions mention pages: %s", raw)
	}
}

func TestSessionsListTheirPages(t *testing.T) {
	h := pagesAgterm(t, zmxholdtest.StartProto(t, 1), false)
	h.EnablePages(nil)
	got := h.Handle(context.Background(), Request{Verb: VerbSessions})
	if !got.OK || len(got.Sessions) != 3 {
		t.Fatalf("got %+v", got)
	}
	want := []Page{{ID: "o1", Kind: "review", Pane: "left", Wide: true, Title: "The plan"},
		{ID: "o2", Kind: "html", Pane: "right", Title: "report.html", Hidden: true}}
	pages := got.Sessions[0].Pages
	if len(pages) != 2 || pages[0] != want[0] || pages[1] != want[1] {
		t.Errorf("pages = %+v, want %+v: a review shown over another session keeps its title, and a replica is left out", pages, want)
	}
	if got.Sessions[2].Pages != nil {
		t.Error("a page row has no pane to lead and must not be offered")
	}
}

func TestAViewIsRefusedWithSomethingToDo(t *testing.T) {
	d := zmxholdtest.StartProto(t, 1)
	h := pagesAgterm(t, d, true)
	h.EnablePages(nil)
	if got := refusal(t, h, Request{Session: "active"}); !strings.Contains(got, "session") {
		t.Errorf("a session that is not an id: %q", got)
	}
	if got := refusal(t, h, Request{Session: pagesSession}); !strings.Contains(got, "reopen the session") {
		t.Errorf("an outdated daemon: %q", got)
	}
	if got := refusal(t, h, Request{Session: pagesSession, Pane: "right"}); !strings.Contains(got, "Live sessions") {
		t.Errorf("a pane with no daemon: %q", got)
	}
	if d.Connections() != 0 {
		t.Error("a refused view touched the daemon")
	}
}

// Two clients of this bridge on one daemon take the lead from each other, and the fit loses its size.
func TestAViewOfAFittedPaneUsesTheFitsOwnLead(t *testing.T) {
	d := zmxholdtest.StartProto(t, 1)
	h := pagesAgterm(t, d, false)
	hold, err := zmxhold.Open(context.Background(), d.Path, zmxhold.ProtocolV1, zmxhold.Size{Rows: 200, Cols: 41})
	if err != nil {
		t.Fatal(err)
	}
	defer hold.Close()
	// Open returns before the daemon has accepted it, and the count below would miss it.
	for until := time.Now().Add(5 * time.Second); d.Connections() == 0 && time.Now().Before(until); {
		time.Sleep(time.Millisecond)
	}
	h.height.held = &heightHold{hold: hold, daemon: filepath.Base(d.Path)}
	lead, err := h.leadPane(context.Background(), pagesSession, "left")
	if err != nil {
		t.Fatal(err)
	}
	lead.Release()
	if d.Connections() != 1 {
		t.Errorf("%d connections to the daemon, want the fit's alone", d.Connections())
	}
	if hold.Err() != nil {
		t.Error("ending the view let the fit go")
	}
}

func TestTheNewestViewOfAPaneWins(t *testing.T) {
	var p pageViews
	ctx, end, err := p.claim(context.Background(), "A")
	if err != nil {
		t.Fatal(err)
	}
	var over atomic.Bool
	go func() {
		<-ctx.Done()
		time.Sleep(20 * time.Millisecond)
		over.Store(true)
		end()
	}()
	if _, _, err := p.claim(context.Background(), "A"); err != nil {
		t.Fatalf("the pane was not free after its view ended: %v", err)
	}
	if !over.Load() {
		t.Fatal("the second view began before the first had let go")
	}
	for _, id := range []string{"B", "C", "D"} {
		if _, _, err := p.claim(context.Background(), id); err != nil {
			t.Fatal(err)
		}
	}
	if _, _, err := p.claim(context.Background(), "E"); err == nil {
		t.Fatal("the bound on views is not held")
	}
}

// Unpairing is the remedy for a stolen phone, and the pin is only read in a handshake.
func TestUnpairingEndsAnOpenView(t *testing.T) {
	var gone atomic.Bool
	p := pageViews{paired: func() []*x509.Certificate {
		if gone.Load() {
			return nil
		}
		return []*x509.Certificate{{Raw: []byte("phone")}}
	}}
	ctx, end, err := p.claim(WithPhone(context.Background(), []byte("phone")), "A")
	if err != nil {
		t.Fatal(err)
	}
	defer end()
	if !p.stillPaired(ctx) {
		t.Fatal("a paired phone was taken for an unpaired one")
	}
	gone.Store(true)
	select {
	case <-ctx.Done():
	case <-time.After(3 * pairedCheckEvery):
		t.Fatal("the view outlived its phone's pairing")
	}
}

func TestLettingTheFitGoEndsTheViewUnderIt(t *testing.T) {
	d := zmxholdtest.StartProto(t, 1)
	h := pagesAgterm(t, d, false)
	hold, err := zmxhold.Open(context.Background(), d.Path, zmxhold.ProtocolV1, zmxhold.Size{Rows: 200, Cols: 41})
	if err != nil {
		t.Fatal(err)
	}
	h.height.held = &heightHold{hold: hold, daemon: filepath.Base(d.Path), socketPath: d.Path,
		proto: zmxhold.ProtocolV1, original: zmxhold.Size{Rows: 56, Cols: 41}}
	lead, err := h.leadPane(context.Background(), pagesSession, "left")
	if err != nil {
		t.Fatal(err)
	}
	h.height.mu.Lock()
	h.letGoLocked(context.Background(), nil, 0)
	h.height.mu.Unlock()
	select {
	case <-lead.Lost():
	case <-time.After(time.Second):
		t.Fatal("the view was left holding a pane nobody leads")
	}
	lead.Release()
	if len(h.height.leads) != 0 {
		t.Fatal("the lead is still on record")
	}
}
