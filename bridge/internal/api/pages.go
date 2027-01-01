package api

import (
	"context"
	"crypto/x509"
	"errors"
	"fmt"
	"log"
	"net"
	"path/filepath"
	"sync"
	"time"

	"github.com/isachivka/agterm-remote/bridge/internal/agterm"
	"github.com/isachivka/agterm-remote/bridge/internal/pages"
	"github.com/isachivka/agterm-remote/bridge/internal/styled"
	"github.com/isachivka/agterm-remote/bridge/internal/zmxhold"
)

// VerbPageView moves the pages agterm shows over one pane to the phone, for as long as the
// connection lasts. Its connection stays open: see [Handler.Stream].
const VerbPageView = "page.view"

// VerbPageConnect is one connection of a page that lives on this Mac, for the phone that has the page
// open through [VerbPageView]. After the answer the connection belongs to the page and its server.
const VerbPageConnect = "page.connect"

// maxViews is how many panes may be on phones at once. Each one is a pane the owner sees covered on
// the Mac, so this is a bound on a fault and not a number anybody should meet.
const maxViews = 4

// Page is a review or an HTML page shown over a session.
type Page struct {
	ID string `json:"id"`
	// Kind is review, html, url, image, markdown, text, pdf or document.
	Kind string `json:"kind"`
	// Pane is left or right. A page over the whole session goes with the left one, whose viewer agterm
	// offers it to, and says so in Wide.
	Pane string `json:"pane"`
	// Wide is a page over the whole session: it covers both panes.
	Wide  bool   `json:"wide,omitempty"`
	Title string `json:"title"`
	// Hidden is a page the owner put out of sight on the Mac without closing it.
	Hidden bool `json:"hidden"`
}

// pageViews is the panes now on phones.
type pageViews struct {
	mu sync.Mutex
	// on is off by default; see EnablePages.
	on bool
	// paired is the phones paired right now. Nil only in a test.
	paired func() []*x509.Certificate
	views  map[string]*pageView
	// forwards is what each view's phone may connect to.
	forwards map[viewed]phoneForwards
}

// viewed is a pane as a phone names it.
type viewed struct{ session, pane string }

// phoneForwards belongs to the phone that holds the view and to no other, paired or not.
type phoneForwards struct {
	*pages.Forwards
	certificate string
}

type pageView struct {
	cancel context.CancelFunc
	done   chan struct{}
}

// pairedCheckEvery is how long an unpaired phone keeps a view that was open.
const pairedCheckEvery = 2 * time.Second

// EnablePages turns on the page verb and the list of pages. Called before anything is served.
//
// paired is read for as long as a view lasts, not only when it opens. The pin is checked in the
// handshake, and a view has no other end: a phone unpaired because it was stolen would otherwise keep
// the page it had, and the page's power to type, for as long as it stayed connected.
func (h *Handler) EnablePages(paired func() []*x509.Certificate) {
	h.pages.on, h.pages.paired = true, paired
}

// Streams reports whether verb is served by [Handler.Stream]. False while pages are off, so the verb is
// then refused by name like any other this bridge does not know.
func (h *Handler) Streams(verb string) bool {
	return h.pages.on && (verb == VerbPageView || verb == VerbPageConnect)
}

// Stream answers req once through reply, and if that answer was ok serves the pane's pages on conn
// until the view ends, or one connection of such a page until either end closes it. The phone must wait for the answer before it sends anything.
func (h *Handler) Stream(ctx context.Context, req Request, conn net.Conn, reply func(Response) error) {
	if !h.pages.stillPaired(ctx) {
		_ = reply(fail("this phone is no longer paired"))
		return
	}
	if req.Verb == VerbPageConnect {
		h.connectPage(ctx, req, conn, reply)
		return
	}
	paneID, err := h.paneID(ctx, req)
	if err != nil {
		_ = reply(fail(err.Error()))
		return
	}
	// The pane is reserved BEFORE its lead is taken. The other way round, a phone that reconnects while
	// its first request is still being answered takes the lead from itself, and neither view works.
	ctx, end, err := h.pages.claim(ctx, paneID)
	if err != nil {
		_ = reply(fail(err.Error()))
		return
	}
	defer end()
	lead, err := h.leadPane(ctx, req.Session, req.Pane)
	if err != nil {
		_ = reply(fail(err.Error()))
		return
	}
	if err := reply(Response{OK: true}); err != nil {
		lead.Release()
		return
	}
	forwards, unshare := h.pages.share(ctx, req)
	defer unshare()
	reason := pages.View{Client: h.client, Lead: lead, Session: req.Session, PaneID: paneID, Kinds: req.Kinds,
		Forwards: forwards}.Run(ctx, conn)
	log.Printf("pages: a view ended (%s)", reason)
}

// connectPage joins conn to the address of a page this phone has open. Refused like any other request
// when it has none: a phone can reach through here what agterm is showing it, and nothing else.
func (h *Handler) connectPage(ctx context.Context, req Request, conn net.Conn, reply func(Response) error) {
	forwards, err := h.pages.sharedWith(ctx, req)
	if err != nil {
		_ = reply(fail(err.Error()))
		return
	}
	tunnel, err := forwards.Open(ctx, req.Page, req.Offer)
	if err != nil {
		_ = reply(fail(err.Error()))
		return
	}
	if reply(Response{OK: true}) != nil {
		tunnel.Close()
		return
	}
	tunnel.Carry(conn)
}

// share records what the view about to run lets its phone connect to.
func (p *pageViews) share(ctx context.Context, req Request) (*pages.Forwards, func()) {
	pane, _ := paneFor(req)
	at, f := viewed{req.Session, string(pane)}, pages.NewForwards()
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.forwards == nil {
		p.forwards = map[viewed]phoneForwards{}
	}
	p.forwards[at] = phoneForwards{f, phoneOf(ctx)}
	return f, func() {
		p.mu.Lock()
		defer p.mu.Unlock()
		delete(p.forwards, at)
	}
}

func (p *pageViews) sharedWith(ctx context.Context, req Request) (*pages.Forwards, error) {
	if err := validateSessionID(req.Session); err != nil {
		return nil, err
	}
	pane, err := paneFor(req)
	if err != nil {
		return nil, err
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	f, ok := p.forwards[viewed{req.Session, string(pane)}]
	if !ok || f.certificate != phoneOf(ctx) {
		return nil, errors.New("that page is no longer open on this phone")
	}
	return f.Forwards, nil
}

// phoneOf is the certificate the connection authenticated with.
func phoneOf(ctx context.Context) string {
	certificate, _ := ctx.Value(phoneKey{}).(string)
	return certificate
}

// paneID checks the request and finds the stable identity of the pane it names.
func (h *Handler) paneID(ctx context.Context, req Request) (string, error) {
	if err := validateSessionID(req.Session); err != nil {
		return "", err
	}
	pane, err := paneFor(req)
	if err != nil {
		return "", err
	}
	tree, err := h.client.Tree(ctx)
	if err != nil {
		return "", errors.New(describe(err))
	}
	for _, ws := range tree.Workspaces {
		for _, s := range ws.Sessions {
			if s.ID != req.Session {
				continue
			}
			for _, surface := range s.Surfaces {
				if surface.Kind == string(pane) && surface.PaneID != "" {
					return surface.PaneID, nil
				}
			}
		}
	}
	return "", errors.New("that pane is no longer open on the Mac. Refresh the list")
}

// paneLead is a view's hold on its pane: its own connection, or the tall fit's.
type paneLead struct {
	h      *Handler
	daemon string
	// hold is the view's own connection, nil when the fit led the pane already.
	hold *zmxhold.Hold
	size zmxhold.Size
	// underFit says the fit leads, so losing hold's role means nothing. Guarded by height.mu.
	underFit bool

	lost chan struct{}
	once sync.Once
}

func (l *paneLead) Lost() <-chan struct{} { return l.lost }

// end tells the view its pane is led by somebody else.
func (l *paneLead) end() { l.once.Do(func() { close(l.lost) }) }

func (l *paneLead) Release() {
	l.h.height.mu.Lock()
	if l.h.height.leads[l.daemon] == l {
		delete(l.h.height.leads, l.daemon)
	}
	l.h.height.mu.Unlock()
	if l.hold == nil {
		return
	}
	if err := l.hold.Release(l.size); err != nil {
		log.Printf("pages: letting the pane go failed (%v)", err)
	}
}

// leadPane is the ONE place a page view gets a pane's lead, and it knows about the tall fit.
//
// Two clients of this bridge on one daemon would take the lead from each other, and the one that
// let go would leave the pane to agterm at agterm's size - measured 2026-12-30: a fit at 200 rows
// was back at 56 as soon as a second client came and went. So a view of a pane the fit holds uses the
// fit's own connection, and a fit pressed during a view takes the view over: see holdHeight.
func (h *Handler) leadPane(ctx context.Context, session, pane string) (*paneLead, error) {
	if pane == "" {
		pane = string(agterm.PaneLeft)
	}
	inv, err := h.client.ZmxList(ctx)
	if err != nil {
		return nil, errors.New(describe(err))
	}
	entry, ok := styled.Entry(inv.Entries, session, pane)
	if !ok || inv.SocketDir == "" {
		return nil, errors.New("this page can only be shown on the Mac. Turn on Live sessions in agterm's settings and restart it")
	}
	if entry.Outdated {
		return nil, errors.New("this pane was opened before agterm was updated. Open the page on the Mac, or reopen the session there")
	}

	// opMu because the fit's record is read below; the order is opMu, then height.mu, as everywhere.
	h.opMu.Lock()
	defer h.opMu.Unlock()
	h.height.mu.Lock()
	defer h.height.mu.Unlock()
	lead := &paneLead{h: h, daemon: entry.Daemon, lost: make(chan struct{})}
	held := h.height.held
	switch {
	case held != nil && held.daemon == entry.Daemon && held.hold.Err() == nil:
		if err := held.hold.Claim(held.hold.Held()); err != nil {
			return nil, fmt.Errorf("the pane could not be taken over: %w", err)
		}
		lead.underFit = true
	case held != nil && held.daemon == entry.Daemon, h.owes(entry.Daemon),
		h.store != nil && recordNames(h.store.Active, entry.Daemon):
		// The pty may still be at a fit's height. Read now, that would pass for its own size, and be
		// put back as such.
		return nil, errors.New("this pane is still being put back after a phone fit. Run \"Undo phone fit\" on the Mac and try again")
	default:
		size, err := h.ptySize(int(entry.LeaderPID))
		if err != nil {
			return nil, errors.New("the size of that pane could not be read. Try again")
		}
		lead.size = zmxhold.Size{Rows: size.Rows, Cols: size.Cols}
		if lead.hold, err = zmxhold.OpenManaged(ctx, filepath.Join(inv.SocketDir, entry.Daemon), lead.size); err != nil {
			return nil, fmt.Errorf("the pane could not be taken over: %w", err)
		}
		// Ends with the hold: Lost closes when its connection does.
		go func() {
			<-lead.hold.Lost()
			h.height.mu.Lock()
			defer h.height.mu.Unlock()
			if !lead.underFit {
				lead.end()
			}
		}()
	}
	if h.height.leads == nil {
		h.height.leads = map[string]*paneLead{}
	}
	h.height.leads[entry.Daemon] = lead
	return lead, nil
}

// claim reserves a pane for one view and returns the view's context and what to call when it is over.
//
// The newest wins: a view already there is ended, and waited for, because a lost connection is noticed
// here seconds later than on the phone and the phone is back by then.
func (p *pageViews) claim(ctx context.Context, paneID string) (context.Context, func(), error) {
	for {
		p.mu.Lock()
		old := p.views[paneID]
		if old == nil {
			break
		}
		p.mu.Unlock()
		old.cancel()
		select {
		case <-old.done:
		case <-ctx.Done():
			return nil, nil, ctx.Err()
		}
	}
	defer p.mu.Unlock()
	if len(p.views) >= maxViews {
		return nil, nil, errors.New("too many pages are open on phones. Close one and try again")
	}
	if p.views == nil {
		p.views = map[string]*pageView{}
	}
	ctx, cancel := context.WithCancel(ctx)
	v := &pageView{cancel: cancel, done: make(chan struct{})}
	p.views[paneID] = v
	go func() {
		tick := time.NewTicker(pairedCheckEvery)
		defer tick.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-tick.C:
				if !p.stillPaired(ctx) {
					log.Printf("pages: a view ended because its phone was unpaired")
					cancel()
					return
				}
			}
		}
	}()
	return ctx, func() {
		cancel()
		p.mu.Lock()
		delete(p.views, paneID)
		p.mu.Unlock()
		close(v.done)
	}, nil
}

// stillPaired compares the certificate this connection authenticated with against the phones paired now.
func (p *pageViews) stillPaired(ctx context.Context) bool {
	if p.paired == nil {
		return true
	}
	certificate := phoneOf(ctx)
	for _, c := range p.paired() {
		if string(c.Raw) == certificate {
			return true
		}
	}
	return false
}

// pagesOf lists what is shown over s. titles are the reviews of every session, because a review can
// be shown over a session that is not its own.
func pagesOf(s agterm.Session, titles map[string]string) []Page {
	// A page row has no terminal, so no pane to lead and no way to move it.
	if s.Content == "page" {
		return nil
	}
	var out []Page
	for _, o := range s.HTMLOverlays {
		if o.Replica || o.ID == "" {
			continue
		}
		p := Page{ID: o.ID, Kind: "html", Pane: string(agterm.PaneLeft), Wide: o.Pane == "", Title: o.Title, Hidden: o.Hidden}
		if o.Pane == string(agterm.PaneRight) {
			p.Pane = o.Pane
		}
		source := o.File
		switch {
		case o.Review != "":
			p.Kind, p.Title = "review", titles[o.Review]
		case o.URL != "":
			p.Kind, source = "url", o.URL
		case o.Image != "":
			p.Kind, source = "image", o.Image
		case o.Markdown != "":
			p.Kind, source = "markdown", o.Markdown
		case o.PDF != "":
			p.Kind, source = "pdf", o.PDF
		case o.Document != "":
			p.Kind, source = "document", o.Document
		case len(o.Text) > 0:
			p.Kind = "text"
		}
		if p.Title == "" && source != "" {
			p.Title = filepath.Base(source)
		}
		out = append(out, p)
	}
	return out
}
