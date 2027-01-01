package pages

import (
	"bufio"
	"context"
	"encoding/json"
	"io"
	"log"
	"net"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/isachivka/agterm-remote/bridge/internal/agterm"
	"github.com/isachivka/agterm-remote/bridge/internal/agterm/agtermtest"
)

const (
	session = "11111111-1111-4111-8111-111111111111"
	paneID  = "22222222-2222-4222-8222-222222222222"
	wait    = 5 * time.Second
)

type fakeLead struct {
	lost     chan struct{}
	released chan struct{}
	once     sync.Once
}

func (l *fakeLead) Lost() <-chan struct{} { return l.lost }
func (l *fakeLead) Release()              { l.once.Do(func() { close(l.released) }) }

// lines is one end of a stream, read in the background so a test can say what must NOT arrive.
type lines struct {
	conn net.Conn
	in   chan map[string]any
}

func follow(conn net.Conn) *lines {
	l := &lines{conn: conn, in: make(chan map[string]any, 64)}
	go func() {
		defer close(l.in)
		s := bufio.NewScanner(conn)
		s.Buffer(nil, 1<<20)
		for s.Scan() {
			var m map[string]any
			if json.Unmarshal(s.Bytes(), &m) == nil {
				l.in <- m
			}
		}
	}()
	return l
}

func (l *lines) send(t *testing.T, line string) {
	t.Helper()
	_ = l.conn.SetWriteDeadline(time.Now().Add(wait))
	if _, err := l.conn.Write([]byte(line + "\n")); err != nil {
		t.Fatalf("send: %v", err)
	}
}

func (l *lines) next(t *testing.T) map[string]any {
	t.Helper()
	select {
	case m, ok := <-l.in:
		if !ok {
			t.Fatal("the stream ended")
		}
		return m
	case <-time.After(wait):
		t.Fatal("nothing arrived")
	}
	return nil
}

func (l *lines) awaitClosed(t *testing.T) {
	t.Helper()
	timeout := time.After(wait)
	for {
		select {
		case _, ok := <-l.in:
			if !ok {
				return
			}
		case <-timeout:
			t.Fatal("the stream was left open")
		}
	}
}

type rig struct {
	fake             *agtermtest.Fake
	present, phone   *lines
	serves           chan *lines
	lead             *fakeLead
	reason           chan string
	refuseServeToken string
	forwards         *Forwards
}

const allKinds = `"lead.report","offer.id","asks.only","pending.snapshot","page.request","page.rejected","page.close","page.closed","page.command","page.state","page.review"`

func start(t *testing.T, hello string) *rig {
	t.Helper()
	log.SetOutput(io.Discard)
	r := &rig{serves: make(chan *lines, 4), reason: make(chan string, 1), forwards: NewForwards(),
		lead: &fakeLead{lost: make(chan struct{}), released: make(chan struct{})}}
	r.fake = agtermtest.Start(t, func(req agtermtest.Request) any {
		if req.Target == "spent" {
			return agtermtest.Err("page not claimable")
		}
		return agtermtest.OK(map[string]any{})
	})
	presents := make(chan *lines, 1)
	r.fake.Stream(func(req agtermtest.Request, conn net.Conn) {
		if req.Cmd == "zmx.present" {
			presents <- follow(conn)
		} else {
			r.serves <- follow(conn)
		}
	})
	mine, theirs := net.Pipe()
	r.phone = follow(mine)
	over := make(chan struct{})
	// The view goes with its test, or it reads the limits the next one is changing.
	t.Cleanup(func() {
		mine.Close()
		select {
		case <-over:
		case <-time.After(wait):
			t.Error("the view outlived its phone")
		}
	})
	go func() {
		defer close(over)
		r.reason <- View{Client: agterm.New(r.fake.Path), Lead: r.lead, Session: session, PaneID: paneID,
			Kinds: []string{"page.review", "page.forward", "overlay.request"}, Forwards: r.forwards}.Run(context.Background(), theirs)
	}()
	select {
	case r.present = <-presents:
	case <-time.After(wait):
		t.Fatal("no presentation stream was opened")
	}
	if f := r.present.next(t); f["kind"] != "hello" {
		t.Fatalf("the first frame is %v, want hello", f)
	} else if kinds := toJSON(f["hello"]); !strings.Contains(kinds, "page.review") || !strings.Contains(kinds, "page.forward") || strings.Contains(kinds, "overlay.request") {
		t.Fatalf("hello = %s: a kind outside the closed set must not be declared", kinds)
	}
	r.present.send(t, `{"gen":7,"rev":0,"kind":"hello","hello":{"kinds":[`+hello+`]}}`)
	return r
}

func toJSON(v any) string { b, _ := json.Marshal(v); return string(b) }

// lead consumes the lead report every working view opens with.
func (r *rig) led(t *testing.T) {
	t.Helper()
	f := r.present.next(t)
	if f["kind"] != "lead.report" || !strings.Contains(toJSON(f), paneID) || f["gen"] != float64(7) {
		t.Fatalf("got %v, want a lead report naming the pane", f)
	}
}

func (r *rig) offer(t *testing.T) *lines {
	t.Helper()
	r.present.send(t, `{"gen":7,"rev":1,"kind":"page.request","page":{"page":"P","offer":3,"token":"secret","source":{"review":{"id":"R"}}}}`)
	m := r.phone.next(t)
	if m["kind"] != "page.request" {
		t.Fatalf("the phone got %v, want the page", m)
	}
	if strings.Contains(toJSON(m), "secret") {
		t.Fatal("the claim token reached the phone")
	}
	select {
	case s := <-r.serves:
		return s
	case <-time.After(wait):
		t.Fatal("the page was never claimed")
	}
	return nil
}

func (r *rig) awaitEnd(t *testing.T, want string) {
	t.Helper()
	select {
	case got := <-r.reason:
		if got != want {
			t.Fatalf("the view ended %q, want %q", got, want)
		}
	case <-time.After(wait):
		t.Fatal("the view never ended")
	}
	select {
	case <-r.lead.released:
	default:
		t.Fatal("the lead was not released")
	}
}

func TestAPageTravelsBothWaysAndItsTokenDoesNot(t *testing.T) {
	r := start(t, allKinds)
	r.led(t)
	serve := r.offer(t)

	r.phone.send(t, `{"type":"serve","page":"P","offer":3,"body":{"id":1,"kind":"resource","path":"state"}}`)
	if f := serve.next(t); f["kind"] != "resource" || f["path"] != "state" {
		t.Fatalf("agterm got %v", f)
	}
	serve.send(t, `{"id":1,"kind":"end"}`)
	if m := r.phone.next(t); m["type"] != "serve" || m["page"] != "P" || m["offer"] != float64(3) {
		t.Fatalf("the phone got %v", m)
	}
	r.phone.send(t, `{"type":"return"}`)
	r.awaitEnd(t, EndReturned)
	serve.awaitClosed(t)
	r.present.awaitClosed(t)
}

// What a phone holding an older offer, or making one up, can do: nothing.
func TestFramesOutsideTheClosedSetsAreDropped(t *testing.T) {
	r := start(t, allKinds)
	r.led(t)
	serve := r.offer(t)

	for _, line := range []string{
		`{"type":"serve","page":"P","offer":2,"body":{"id":1,"kind":"review","data":""}}`,
		`{"type":"serve","page":"other","offer":3,"body":{"id":1,"kind":"review","data":""}}`,
		`{"type":"serve","page":"P","offer":3,"body":{"id":1,"kind":"chunk","data":""}}`,
	} {
		r.phone.send(t, line)
	}
	for _, line := range []string{
		`{"type":"page","kind":"lead.report","page":"P","offer":3,"body":{}}`,
		`{"type":"page","kind":"page.state","page":"P","offer":2,"body":{}}`,
		`{"type":"ask","body":{"id":"never asked","button":"yes"}}`,
	} {
		r.phone.send(t, line)
	}
	// The first thing through on each stream is the first thing that was allowed.
	r.phone.send(t, `{"type":"serve","page":"P","offer":3,"body":{"id":9,"kind":"cancel"}}`)
	if f := serve.next(t); f["kind"] != "cancel" {
		t.Fatalf("a dropped frame reached the page channel: %v", f)
	}
	r.phone.send(t, `{"type":"page","kind":"page.state","page":"P","offer":3,"body":{"page":"forged","offer":99,"load":"loaded"}}`)
	f := r.present.next(t)
	page, _ := f["page"].(map[string]any)
	if f["kind"] != "page.state" || page["page"] != "P" || page["offer"] != float64(3) || page["load"] != "loaded" {
		t.Fatalf("agterm got %v, want the state under the page and offer held here", f)
	}
}

func TestAnAnswerCarriesTheQuestionsOwnIdentity(t *testing.T) {
	r := start(t, allKinds)
	r.led(t)
	r.present.send(t, `{"gen":7,"rev":1,"kind":"ask.request","ask":{"id":"Q","owner":4,"offer":8,"title":"Go?"}}`)
	if m := r.phone.next(t); m["kind"] != "ask.request" {
		t.Fatalf("the phone got %v", m)
	}
	r.phone.send(t, `{"type":"ask","body":{"id":"Q","owner":1,"offer":1,"button":"yes","extra":true}}`)
	f := r.present.next(t)
	if got := toJSON(f["ask"]); f["kind"] != "ask.resolve" || got != `{"button":"yes","id":"Q","offer":8,"owner":4}` {
		t.Fatalf("agterm got %v %s", f["kind"], got)
	}
}

func TestAPingIsAnsweredAndAStaleFrameIgnored(t *testing.T) {
	r := start(t, allKinds)
	r.led(t)
	r.present.send(t, `{"gen":6,"rev":5,"kind":"ended"}`)
	r.present.send(t, `{"gen":7,"rev":2,"kind":"ping"}`)
	if f := r.present.next(t); f["kind"] != "ack" || f["gen"] != float64(7) {
		t.Fatalf("agterm got %v, want an ack", f)
	}
}

func TestTheViewEndsWhenTheOwnerTakesThePane(t *testing.T) {
	r := start(t, allKinds)
	r.led(t)
	serve := r.offer(t)
	close(r.lead.lost)
	// agterm asks for the text typed last before it takes the page, and the phone must get to answer,
	// after the page was closed as well as before.
	serve.send(t, `{"id":0,"kind":"review.push","push":"flush"}`)
	if m := r.phone.next(t); m["type"] != "serve" || !strings.Contains(toJSON(m), "flush") {
		t.Fatalf("the phone got %v, want agterm's request for the last text", m)
	}
	r.present.send(t, `{"gen":7,"rev":2,"kind":"page.close","page":{"page":"P"}}`)
	if m := r.phone.next(t); m["kind"] != "page.close" {
		t.Fatalf("the phone got %v", m)
	}
	r.phone.send(t, `{"type":"serve","page":"P","offer":3,"body":{"id":5,"kind":"resource","path":"state"}}`)
	r.phone.send(t, `{"type":"serve","page":"P","offer":3,"body":{"id":6,"kind":"review","data":"bGFzdA=="}}`)
	if f := serve.next(t); f["id"] != float64(6) {
		t.Fatalf("agterm got %v, want the last text and nothing else for a closed page", f)
	}
	serve.conn.Close()
	if m := r.phone.next(t); m["type"] != "end" || m["reason"] != EndTaken {
		t.Fatalf("the phone got %v", m)
	}
	r.awaitEnd(t, EndTaken)
}

func TestAViewWithNothingToShowGivesThePaneBack(t *testing.T) {
	old := emptyLimit
	emptyLimit = 100 * time.Millisecond
	defer func() { emptyLimit = old }()
	r := start(t, allKinds)
	r.led(t)
	if m := r.phone.next(t); m["reason"] != EndEmpty {
		t.Fatalf("the phone got %v", m)
	}
	r.awaitEnd(t, EndEmpty)
}

func TestAnEndedSessionIsSaidSoWhateverThePhoneDeclared(t *testing.T) {
	r := start(t, allKinds)
	r.led(t)
	r.present.send(t, `{"gen":7,"rev":1,"kind":"ended"}`)
	r.awaitEnd(t, EndSession)
}

// A phone that stops reading must not stop anybody reading agterm for as long as agterm waits.
func TestAFullOutboxGivesUpBeforeAgtermDoes(t *testing.T) {
	o := newOutbox()
	if err := o.put(make([]byte, outboxBytes)); err != nil {
		t.Fatal(err)
	}
	began := time.Now()
	if err := o.put([]byte("x")); err != errSlow {
		t.Fatalf("got %v, want errSlow", err)
	}
	if took := time.Since(began); took >= 5*time.Second {
		t.Fatalf("gave up after %v, later than agterm", took)
	}
	waiting := make(chan error, 1)
	go func() { waiting <- o.put([]byte("x")) }()
	if _, ok := o.take(func() {}); !ok {
		t.Fatal("nothing to take")
	}
	if err := <-waiting; err != nil {
		t.Fatalf("room was made and the line refused: %v", err)
	}
	o.finish([]byte("last"), func() {})
	if err := o.put([]byte("late")); err == nil {
		t.Fatal("a line was queued after the last one")
	}
	for _, want := range []string{"x", "last"} {
		if line, ok := o.take(func() {}); !ok || string(line) != want {
			t.Fatalf("took %q, want %q", line, want)
		}
	}
	if _, ok := o.take(func() {}); ok {
		t.Fatal("the box did not end")
	}
}

func TestAnAgtermThatCannotHandPagesOverIsSaidSo(t *testing.T) {
	r := start(t, `"lead.report"`)
	if m := r.phone.next(t); m["reason"] != EndUnsupported {
		t.Fatalf("the phone got %v", m)
	}
	r.awaitEnd(t, EndUnsupported)
}

// A page that cannot be claimed gives everything back. Rejecting it would dismiss a new page.
func TestAnUnclaimablePageIsGivenBackNotRejected(t *testing.T) {
	r := start(t, allKinds)
	r.led(t)
	r.present.send(t, `{"gen":7,"rev":1,"kind":"page.request","page":{"page":"P","offer":3,"token":"spent","source":{"review":{}}}}`)
	r.awaitEnd(t, EndLost)
	for f := range r.present.in {
		if f["kind"] == "page.rejected" {
			t.Fatal("the page was rejected")
		}
	}
}

func TestALostChannelIsReportedAndTheNextOfferTakesOver(t *testing.T) {
	r := start(t, allKinds)
	r.led(t)
	serve := r.offer(t)
	serve.conn.Close()
	if m := r.phone.next(t); m["type"] != "lost" || m["page"] != "P" {
		t.Fatalf("the phone got %v, want lost", m)
	}
	r.present.send(t, `{"gen":7,"rev":2,"kind":"page.request","page":{"page":"P","offer":4,"token":"again","source":{"review":{}}}}`)
	if m := r.phone.next(t); m["kind"] != "page.request" {
		t.Fatalf("the phone got %v", m)
	}
	second := <-r.serves
	r.phone.send(t, `{"type":"serve","page":"P","offer":3,"body":{"id":1,"kind":"resource","path":"state"}}`)
	r.phone.send(t, `{"type":"serve","page":"P","offer":4,"body":{"id":2,"kind":"resource","path":"text"}}`)
	if f := second.next(t); f["path"] != "text" {
		t.Fatalf("the new channel got %v, sent under the old offer", f)
	}
}

// agterm says the review closed and then answers the submit that closed it, in that order.
func TestTheAnswerToASubmitArrivesAfterThePageClosed(t *testing.T) {
	r := start(t, allKinds)
	r.led(t)
	serve := r.offer(t)
	r.present.send(t, `{"gen":7,"rev":2,"kind":"page.close","page":{"page":"P"}}`)
	if m := r.phone.next(t); m["kind"] != "page.close" {
		t.Fatalf("the phone got %v", m)
	}
	serve.send(t, `{"id":1,"kind":"reply","response":"{}"}`)
	if m := r.phone.next(t); m["type"] != "serve" || !strings.Contains(toJSON(m), "reply") {
		t.Fatalf("the phone got %v, want the answer", m)
	}
	r.phone.send(t, `{"type":"return"}`)
	r.awaitEnd(t, EndReturned)
	serve.awaitClosed(t)
}
