// Package pages carries the pages agterm shows over a session - reviews and HTML overlays - to the
// phone and back, live.
//
// # Who decides what
//
// agterm does. It hands a page to a viewer that leads the page's pane, and takes it back when that
// viewer goes. This package is such a viewer on behalf of one phone: it holds the lead, speaks
// agterm's presentation stream, claims each page agterm offers, and passes the frames on.
//
// # What the phone cannot do
//
// The phone never sees a claim token and never names one, so it can reach a page only through an
// offer agterm made on THIS connection. Every message it sends about a page is matched to a page and
// an offer that are current, and the frames built from it carry the numbers this side holds rather
// than the ones it sent. A frame outside the two closed sets below is dropped. What is inside them
// includes `bridge`, a page's own agterm request: agterm decodes and bounds that one itself, exactly
// as it does for the same page on the Mac.
//
// # Ending is one act
//
// The lead, the presentation stream and every page channel are let go together. Measured against
// agterm 0.50.0 on 2026-12-30: a page channel left open on its own keeps the page away from the Mac
// and goes on accepting edits.
package pages

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"log"
	"net"
	"slices"
	"sync"
	"time"

	"github.com/isachivka/agterm-remote/bridge/internal/agterm"
)

const (
	// protocolVersion is agterm's presentation protocol, as 0.50.0 speaks it.
	protocolVersion = 1
	// beatEvery and silenceLimit bound how long a phone that vanished keeps a page off the Mac. A
	// lost mobile connection closes nothing by itself: the socket simply stops delivering.
	beatEvery    = 5 * time.Second
	silenceLimit = 20 * time.Second
	// phoneWriteTimeout is one frame's time to reach the phone, over a mobile network.
	phoneWriteTimeout = 20 * time.Second
	// maxPages is the pages one pane can hold at once, twice over: its own and the session's.
	maxPages = 4
	// lastWords is how long a closed page's channel may still speak. agterm announces the close of a
	// review it just took BEFORE it answers the submit on that channel - found live, 2026-12-30 - and a
	// phone that lost the answer could not tell a review sent from one that was not.
	//
	// The same goes for text: agterm asks for what was typed last on the channel of a page it is moving.
	lastWords = 10 * time.Second
	// farewell is how long an ended view may spend telling the phone so. The pane's next view waits.
	farewell = 2 * time.Second
)

// emptyLimit is how long a view may hold the pane with nothing to show and nothing to ask. It has to
// outlast agterm offering a page again after a broken channel, which takes one turn of its main loop.
// A variable so a test need not wait for it.
var emptyLimit = 5 * time.Second

// Why a view ended, as the phone is told.
const (
	EndReturned    = "returned"    // the phone gave it back, or left
	EndTaken       = "taken"       // the owner took the pane on the Mac, or another viewer did
	EndSession     = "ended"       // the session is gone
	EndUnsupported = "unsupported" // this agterm cannot hand a page to a phone
	EndLost        = "lost"        // agterm stopped answering
	EndEmpty       = "empty"       // nothing is left to show on this pane
	EndSlow        = "slow"        // the phone could not take the page as fast as agterm requires
)

// required is what agterm must know before it will move a page that is already open.
var required = []string{"lead.report", "offer.id", "asks.only", "pending.snapshot",
	"page.request", "page.rejected", "page.close", "page.closed", "page.command", "page.state"}

// optional is what a phone may add when its build can draw it. Closed, so a phone cannot sign this
// bridge up for work - a terminal overlay, a pick - that nothing here carries.
var optional = []string{"ask.form", "ask.other", "page.content", "page.review", "page.document",
	"page.pdf", "page.text", "page.links", "page.files", "page.expand", "page.table", "page.accept", "page.forward"}

// fromPhonePage are the page-channel frames a phone may send; fromPhone, the presentation ones.
var (
	fromPhonePage = []string{"resource", "cancel", "bridge", "review", "log.tail"}
	fromPhone     = []string{"page.state", "page.closed", "page.rejected", "page.result"}
)

// Lead is the pane's leadership, held for as long as the view lasts.
type Lead interface {
	// Lost closes when somebody else leads.
	Lost() <-chan struct{}
	Release()
}

// View is one phone looking at one pane.
type View struct {
	Client  *agterm.Client
	Lead    Lead
	Session string
	// PaneID is the pane's stable identity, not left or right.
	PaneID string
	// Kinds is what the phone can draw. Anything outside the optional set is ignored.
	Kinds []string
	// Forwards is how the phone reaches pages that live on this Mac. The view fills it and ends it.
	Forwards *Forwards
}

// message is one line between this bridge and the phone, in either direction.
type message struct {
	// Type is present, page, ask, serve, lost, beat, return or end.
	Type  string          `json:"type"`
	Kind  string          `json:"kind,omitempty"`
	Page  string          `json:"page,omitempty"`
	Offer int             `json:"offer,omitempty"`
	Body  json.RawMessage `json:"body,omitempty"`
	// Reason is why the view ended.
	Reason string `json:"reason,omitempty"`
}

// frame is the part of a presentation frame this package reads.
type frame struct {
	Gen   int             `json:"gen"`
	Kind  string          `json:"kind"`
	Rev   int             `json:"rev"`
	Hello json.RawMessage `json:"hello"`
	Page  json.RawMessage `json:"page"`
	Ask   json.RawMessage `json:"ask"`
}

type openPage struct {
	offer int
	// channel is nil for a page the viewer loads itself, and once agterm closed it.
	channel *agterm.Stream
}

type relay struct {
	View
	phone   net.Conn
	present *agterm.Stream
	readers sync.WaitGroup
	out     *outbox

	mu    sync.Mutex
	gen   int
	pages map[string]*openPage
	// closing is the pages agterm closed whose channel still speaks: a review's last text goes there.
	closing map[string]*openPage
	// channels is every page channel still open, those of closed pages included.
	channels map[*agterm.Stream]bool
	asks     map[string]map[string]json.RawMessage
	closed   bool
	// emptySince is when the last page or question went.
	emptySince time.Time

	endOnce sync.Once
	end     chan string
}

// Run serves the view until either side ends it. It owns phone and closes it, and it releases the
// lead whatever happens.
func (v View) Run(ctx context.Context, phone net.Conn) string {
	r := &relay{View: v, phone: phone, out: newOutbox(), pages: map[string]*openPage{},
		closing: map[string]*openPage{}, emptySince: time.Now(),
		channels: map[*agterm.Stream]bool{},
		asks:     map[string]map[string]json.RawMessage{}, end: make(chan string, 1)}
	written := make(chan struct{})
	go func() { defer close(written); r.writePhone() }()
	reason := r.run(ctx)
	r.shutdown(reason, written)
	return reason
}

func (r *relay) run(ctx context.Context) string {
	present, err := r.Client.Present(ctx, r.Session)
	if err != nil {
		log.Printf("pages: agterm would not open the session (%v)", err)
		return EndLost
	}
	r.present = present
	// "ended" is this side's to read, not the phone's to draw, so it is not the phone's to leave out.
	kinds := append([]string{"ended"}, required...)
	for _, k := range r.Kinds {
		if slices.Contains(optional, k) && !slices.Contains(kinds, k) {
			kinds = append(kinds, k)
		}
	}
	if err := r.toAgterm("hello", "hello", map[string]any{
		"device": "android", "kinds": kinds, "mode": "mirror", "version": protocolVersion}); err != nil {
		return EndLost
	}
	r.readers.Add(3)
	go r.readPresent()
	go r.readPhone()
	beats, stopBeats := context.WithCancel(ctx)
	defer stopBeats()
	go r.watch(beats)

	select {
	case reason := <-r.end:
		return reason
	case <-r.Lead.Lost():
		r.drain(ctx)
		return EndTaken
	case <-ctx.Done():
		return EndReturned
	}
}

func (r *relay) finish(reason string) {
	r.endOnce.Do(func() { r.end <- reason })
}

// drain keeps relaying after the lead went, until agterm has closed every page channel. It asks for the
// text typed last before it does, and an answer cut off here is text the owner loses.
func (r *relay) drain(ctx context.Context) {
	limit := time.After(lastWords)
	tick := time.NewTicker(50 * time.Millisecond)
	defer tick.Stop()
	for {
		r.mu.Lock()
		open := len(r.channels)
		r.mu.Unlock()
		if open == 0 {
			return
		}
		select {
		case <-r.end:
			return
		case <-ctx.Done():
			return
		case <-limit:
			return
		case <-tick.C:
		}
	}
}

// shutdown lets everything go together. The lead first: agterm then takes the pages back as from a
// viewer that left, which keeps a review open and a waiting command waiting.
func (r *relay) shutdown(reason string, written <-chan struct{}) {
	r.mu.Lock()
	r.closed = true
	r.Forwards.close()
	var channels []*agterm.Stream
	for c := range r.channels {
		channels = append(channels, c)
	}
	r.mu.Unlock()

	r.Lead.Release()
	if r.present != nil {
		_ = r.present.Close()
	}
	for _, c := range channels {
		_ = c.Close()
	}
	line, _ := json.Marshal(message{Type: "end", Reason: reason})
	r.out.finish(append(line, '\n'), func() { _ = r.phone.SetWriteDeadline(time.Now().Add(farewell)) })
	<-written
	_ = r.phone.Close()
	r.readers.Wait()
}

// watch keeps the connection alive in both directions and ends a view with nothing in it, so that a
// pane is never covered on the Mac for an empty screen on the phone.
func (r *relay) watch(ctx context.Context) {
	defer r.readers.Done()
	beat := time.NewTicker(beatEvery)
	defer beat.Stop()
	look := time.NewTicker(emptyLimit / 5)
	defer look.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-beat.C:
			if r.toPhone(message{Type: "beat"}) != nil {
				return
			}
		case <-look.C:
			r.mu.Lock()
			if len(r.pages)+len(r.channels)+len(r.asks) > 0 {
				r.emptySince = time.Now()
			}
			empty := time.Since(r.emptySince) > emptyLimit
			r.mu.Unlock()
			if empty {
				r.finish(EndEmpty)
				return
			}
		}
	}
}

// --- agterm to phone

func (r *relay) readPresent() {
	defer r.readers.Done()
	rev := -1
	for {
		line, err := r.present.ReadLine()
		if err != nil {
			r.finish(EndLost)
			return
		}
		var f frame
		if json.Unmarshal(line, &f) != nil {
			r.finish(EndLost)
			return
		}
		if f.Kind == "hello" {
			if rev = f.Rev; !r.greet(f) {
				return
			}
			continue
		}
		// A frame from another generation, or one already seen, is not about this connection.
		if rev < 0 || f.Gen != r.generation() || f.Rev <= rev {
			continue
		}
		rev = f.Rev
		if !r.take(f) {
			return
		}
	}
}

func (r *relay) greet(f frame) bool {
	var hello struct {
		Kinds []string `json:"kinds"`
	}
	_ = json.Unmarshal(f.Hello, &hello)
	for _, k := range required {
		if !slices.Contains(hello.Kinds, k) {
			r.finish(EndUnsupported)
			return false
		}
	}
	r.mu.Lock()
	r.gen = f.Gen
	r.mu.Unlock()
	if r.toAgterm("lead.report", "lead", map[string]any{"leaders": []string{r.PaneID}}) != nil {
		r.finish(EndLost)
		return false
	}
	return true
}

// take handles one frame and says whether to go on reading.
func (r *relay) take(f frame) bool {
	switch f.Kind {
	case "ping":
		if r.toAgterm("ack", "", nil) != nil {
			r.finish(EndLost)
			return false
		}
	case "ended":
		r.finish(EndSession)
		return false
	case "page.request":
		return r.offered(f.Page)
	case "page.close":
		id, _ := field[string](f.Page, "page")
		r.forget(id)
		return r.pass(f.Kind, f.Page)
	case "page.command":
		return r.pass(f.Kind, f.Page)
	case "ask.request":
		var ask map[string]json.RawMessage
		id, ok := field[string](f.Ask, "id")
		if !ok || json.Unmarshal(f.Ask, &ask) != nil {
			return true
		}
		r.mu.Lock()
		r.asks[id] = ask
		r.mu.Unlock()
		return r.pass(f.Kind, f.Ask)
	case "ask.dismiss":
		id, _ := field[string](f.Ask, "id")
		r.mu.Lock()
		delete(r.asks, id)
		r.mu.Unlock()
		return r.pass(f.Kind, f.Ask)
	}
	return true
}

func (r *relay) pass(kind string, body json.RawMessage) bool {
	return r.toPhone(message{Type: "present", Kind: kind, Body: body}) == nil
}

// offered claims the page and hands it on without its token.
//
// A page that cannot be claimed ends the whole view rather than being rejected: a rejection of a page
// opened while the phone leads ends it as dismissed, and leaving gives it back to the Mac.
func (r *relay) offered(body json.RawMessage) bool {
	var page map[string]json.RawMessage
	id, ok := field[string](body, "page")
	offer, okOffer := field[int](body, "offer")
	if !ok || !okOffer || json.Unmarshal(body, &page) != nil {
		r.finish(EndUnsupported)
		return false
	}
	token, _ := field[string](body, "token")
	delete(page, "token")
	var source map[string]json.RawMessage
	_ = json.Unmarshal(page["source"], &source)
	_, isURL := source["url"]
	_, isForwarded := source["forwarded"]
	address, _ := field[string](source["forwarded"], "_0")

	var channel *agterm.Stream
	if !isURL && !isForwarded {
		var err error
		if channel, err = r.Client.ServePage(context.Background(), token); err != nil {
			log.Printf("pages: an offered page could not be claimed (%v)", err)
			r.finish(EndLost)
			return false
		}
	}
	r.mu.Lock()
	old := r.pages[id]
	if r.closed || (old == nil && len(r.pages) >= maxPages) {
		r.mu.Unlock()
		if channel != nil {
			_ = channel.Close()
		}
		r.finish(EndUnsupported)
		return false
	}
	r.pages[id] = &openPage{offer: offer, channel: channel}
	if channel != nil {
		r.channels[channel] = true
	}
	r.mu.Unlock()
	if old != nil && old.channel != nil {
		_ = old.channel.Close()
	}
	// Before the offer goes out: the phone connects as soon as it has it.
	if isForwarded {
		r.Forwards.show(id, offer, address)
	} else {
		r.Forwards.hide(id)
	}

	clean, err := json.Marshal(page)
	if err != nil {
		r.finish(EndUnsupported)
		return false
	}
	// The offer goes out before anything the channel may push about it.
	if !r.pass("page.request", clean) {
		return false
	}
	if channel != nil {
		r.readers.Add(1)
		go r.readPage(id, offer, channel)
	}
	return true
}

func (r *relay) readPage(id string, offer int, channel *agterm.Stream) {
	defer r.readers.Done()
	for {
		line, err := channel.ReadLine()
		if err != nil || !json.Valid(line) {
			break
		}
		if r.toPhone(message{Type: "serve", Page: id, Offer: offer, Body: line}) != nil {
			break
		}
	}
	_ = channel.Close()
	r.mu.Lock()
	delete(r.channels, channel)
	if c := r.closing[id]; c != nil && c.channel == channel {
		delete(r.closing, id)
	}
	p := r.pages[id]
	current := p != nil && p.channel == channel
	if current {
		p.channel = nil
	}
	r.mu.Unlock()
	if current {
		// agterm offers the page again if it still wants it here. Until then the phone shows it
		// as frozen rather than typing into nothing.
		_ = r.toPhone(message{Type: "lost", Page: id, Offer: offer})
	}
}

// forget drops a page that is over. Its channel is agterm's to close; see lastWords.
func (r *relay) forget(id string) {
	r.Forwards.hide(id)
	r.mu.Lock()
	p := r.pages[id]
	delete(r.pages, id)
	if p != nil && p.channel != nil && r.channels[p.channel] {
		r.closing[id] = p
	}
	r.mu.Unlock()
	if p != nil && p.channel != nil {
		time.AfterFunc(lastWords, func() { _ = p.channel.Close() })
	}
}

// --- phone to agterm

func (r *relay) readPhone() {
	defer r.readers.Done()
	in := bufio.NewReader(r.phone)
	for {
		_ = r.phone.SetReadDeadline(time.Now().Add(silenceLimit))
		line, err := agterm.ReadFrame(in)
		if err != nil {
			r.finish(EndReturned)
			return
		}
		var m message
		if json.Unmarshal(line, &m) != nil || m.Type == "return" {
			r.finish(EndReturned)
			return
		}
		if err := r.fromPhone(m); err != nil {
			r.finish(EndLost)
			return
		}
	}
}

func (r *relay) fromPhone(m message) error {
	switch m.Type {
	case "serve":
		kind, _ := field[string](m.Body, "kind")
		p := r.current(m.Page, m.Offer)
		if p == nil && kind == "review" {
			p = r.leaving(m.Page, m.Offer)
		}
		if p == nil || p.channel == nil || !slices.Contains(fromPhonePage, kind) {
			return nil
		}
		// A channel that ended under the write is reported by its reader; the view goes on.
		_ = p.channel.WriteLine(m.Body)
	case "page":
		if !slices.Contains(fromPhone, m.Kind) || r.current(m.Page, m.Offer) == nil {
			return nil
		}
		body := map[string]json.RawMessage{}
		if len(m.Body) > 0 && json.Unmarshal(m.Body, &body) != nil {
			return nil
		}
		body["page"], body["offer"] = raw(m.Page), raw(m.Offer)
		if m.Kind == "page.closed" || m.Kind == "page.rejected" {
			r.forget(m.Page)
		}
		return r.toAgterm(m.Kind, "page", body)
	case "ask":
		return r.answerAsk(m)
	}
	return nil
}

// answerAsk resolves a question agterm put to this phone. The id, owner and offer are the ones agterm
// sent; only the answer is the phone's.
func (r *relay) answerAsk(m message) error {
	var answer map[string]json.RawMessage
	id, ok := field[string](m.Body, "id")
	if !ok || json.Unmarshal(m.Body, &answer) != nil {
		return nil
	}
	r.mu.Lock()
	ask := r.asks[id]
	delete(r.asks, id)
	r.mu.Unlock()
	if ask == nil {
		return nil
	}
	body := map[string]json.RawMessage{}
	for _, k := range []string{"id", "owner", "offer"} {
		if v, ok := ask[k]; ok {
			body[k] = v
		}
	}
	for _, k := range []string{"button", "selected", "text"} {
		if v, ok := answer[k]; ok {
			body[k] = v
		}
	}
	return r.toAgterm("ask.resolve", "ask", body)
}

// current is the page the phone named, if the offer it answers is the one in force.
func (r *relay) current(id string, offer int) *openPage { return r.find(r.pages, id, offer) }

// leaving is a page agterm closed whose channel it has not.
func (r *relay) leaving(id string, offer int) *openPage { return r.find(r.closing, id, offer) }

func (r *relay) find(in map[string]*openPage, id string, offer int) *openPage {
	r.mu.Lock()
	defer r.mu.Unlock()
	if p := in[id]; p != nil && p.offer == offer {
		copied := *p
		return &copied
	}
	return nil
}

// --- the two writers

func (r *relay) generation() int {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.gen
}

func (r *relay) toAgterm(kind, key string, body any) error {
	f := map[string]any{"gen": r.generation(), "kind": kind, "rev": 0}
	if key != "" {
		f[key] = body
	}
	line, err := json.Marshal(f)
	if err != nil {
		return err
	}
	return r.present.WriteLine(line)
}

// toPhone queues one message, and ends the view when it cannot.
func (r *relay) toPhone(m message) error {
	line, err := json.Marshal(m)
	if err != nil {
		return err
	}
	if err := r.out.put(append(line, '\n')); err != nil {
		if errors.Is(err, errSlow) {
			r.finish(EndSlow)
		}
		return err
	}
	return nil
}

func (r *relay) writePhone() {
	for {
		line, ok := r.out.take(func() { _ = r.phone.SetWriteDeadline(time.Now().Add(phoneWriteTimeout)) })
		if !ok {
			return
		}
		if _, err := r.phone.Write(line); err != nil {
			r.out.abandon()
			r.finish(EndReturned)
			return
		}
	}
}

func field[T any](body json.RawMessage, name string) (T, bool) {
	var fields map[string]json.RawMessage
	var v T
	if json.Unmarshal(body, &fields) != nil {
		return v, false
	}
	value, ok := fields[name]
	return v, ok && json.Unmarshal(value, &v) == nil
}

func raw(v any) json.RawMessage {
	b, _ := json.Marshal(v)
	return b
}
