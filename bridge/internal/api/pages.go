package api

import (
	"context"
	"errors"
	"fmt"
	"log"
	"net"
	"path/filepath"
	"sync"

	"github.com/isachivka/agterm-remote/bridge/internal/agterm"
	"github.com/isachivka/agterm-remote/bridge/internal/pages"
	"github.com/isachivka/agterm-remote/bridge/internal/styled"
	"github.com/isachivka/agterm-remote/bridge/internal/zmxhold"
)

// VerbPageView moves the pages agterm shows over one pane to the phone, for as long as the
// connection lasts. The one verb whose connection stays open: see [Handler.Stream].
const VerbPageView = "page.view"

// maxViews is how many panes may be on phones at once. Each one is a pane the owner sees covered on
// the Mac, so this is a bound on a fault and not a number anybody should meet.
const maxViews = 4

// Page is a review or an HTML page shown over a session.
type Page struct {
	ID string `json:"id"`
	// Kind is review, html, url, image, markdown, text, pdf or document.
	Kind string `json:"kind"`
	// Pane is left or right. A page over the whole session goes with the left one.
	Pane  string `json:"pane"`
	Title string `json:"title"`
	// Hidden is a page the owner put out of sight on the Mac without closing it.
	Hidden bool `json:"hidden"`
}

// pageViews is the panes now on phones.
type pageViews struct {
	mu sync.Mutex
	// on is off by default; see EnablePages.
	on    bool
	views map[string]*pageView
}

type pageView struct {
	cancel context.CancelFunc
	done   chan struct{}
}

// EnablePages turns on the page verb and the list of pages. Called before anything is served.
func (h *Handler) EnablePages() { h.pages.on = true }

// Streams reports whether verb is served by [Handler.Stream]. False while pages are off, so the verb is
// then refused by name like any other this bridge does not know.
func (h *Handler) Streams(verb string) bool { return h.pages.on && verb == VerbPageView }

// Stream answers req once through reply, and if that answer was ok serves the pane's pages on conn
// until the view ends. The phone must wait for the answer before it sends anything.
func (h *Handler) Stream(ctx context.Context, req Request, conn net.Conn, reply func(Response) error) {
	lead, paneID, err := h.startView(ctx, req)
	if err != nil {
		_ = reply(fail(err.Error()))
		return
	}
	ctx, end, err := h.pages.claim(ctx, paneID)
	if err != nil {
		lead.Release()
		_ = reply(fail(err.Error()))
		return
	}
	defer end()
	if err := reply(Response{OK: true}); err != nil {
		lead.Release()
		return
	}
	reason := pages.View{Client: h.client, Lead: lead, Session: req.Session, PaneID: paneID, Kinds: req.Kinds}.Run(ctx, conn)
	log.Printf("pages: a view ended (%s)", reason)
}

// startView checks the request and takes the lead of its pane.
func (h *Handler) startView(ctx context.Context, req Request) (pages.Lead, string, error) {
	if err := validateSessionID(req.Session); err != nil {
		return nil, "", err
	}
	pane, err := paneFor(req)
	if err != nil {
		return nil, "", err
	}
	tree, err := h.client.Tree(ctx)
	if err != nil {
		return nil, "", errors.New(describe(err))
	}
	paneID := ""
	for _, ws := range tree.Workspaces {
		for _, s := range ws.Sessions {
			if s.ID != req.Session {
				continue
			}
			for _, surface := range s.Surfaces {
				if surface.Kind == string(pane) {
					paneID = surface.PaneID
				}
			}
		}
	}
	if paneID == "" {
		return nil, "", errors.New("that pane is no longer open on the Mac. Refresh the list")
	}
	// The view this phone left behind goes first: a lost connection is noticed here seconds later than
	// on the phone, and its lead must not outlive the one about to be taken.
	h.pages.end(paneID)
	lead, err := h.leadPane(ctx, req.Session, string(pane))
	return lead, paneID, err
}

// leadPane is the ONE place a page view gets a pane's lead, and it knows about the tall fit.
//
// Two clients of this bridge on one daemon would take the lead from each other, and the one that
// let go would leave the pane to agterm at agterm's size - measured 2026-12-30: a fit at 200 rows
// was back at 56 as soon as a second client came and went. So a pane the fit holds is led by the
// fit's own connection, and a view adds nothing and releases nothing.
func (h *Handler) leadPane(ctx context.Context, session, pane string) (pages.Lead, error) {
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

	h.height.mu.Lock()
	defer h.height.mu.Unlock()
	if held := h.height.held; held != nil && held.daemon == entry.Daemon && held.hold.Err() == nil {
		if err := held.hold.Claim(held.hold.Held()); err != nil {
			return nil, fmt.Errorf("the pane could not be taken over: %w", err)
		}
		return fitLead{}, nil
	}
	size, err := h.ptySize(int(entry.LeaderPID))
	if err != nil {
		return nil, errors.New("the size of that pane could not be read. Try again")
	}
	at := zmxhold.Size{Rows: size.Rows, Cols: size.Cols}
	hold, err := zmxhold.OpenManaged(ctx, filepath.Join(inv.SocketDir, entry.Daemon), at)
	if err != nil {
		return nil, fmt.Errorf("the pane could not be taken over: %w", err)
	}
	return ownLead{hold: hold, size: at}, nil
}

// fitLead is a pane the tall fit already leads.
type fitLead struct{}

func (fitLead) Lost() <-chan struct{} { return nil }
func (fitLead) Release()              {}

// ownLead is a pane led for the view alone, at the size it already had.
type ownLead struct {
	hold *zmxhold.Hold
	size zmxhold.Size
}

func (l ownLead) Lost() <-chan struct{} { return l.hold.Lost() }

func (l ownLead) Release() {
	if err := l.hold.Release(l.size); err != nil {
		log.Printf("pages: letting the pane go failed (%v)", err)
	}
}

// claim records a view of a pane and returns its context and what to call when it is over.
func (p *pageViews) claim(ctx context.Context, paneID string) (context.Context, func(), error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.views[paneID] != nil {
		return nil, nil, errors.New("that page is being opened on another phone. Try again")
	}
	if len(p.views) >= maxViews {
		return nil, nil, errors.New("too many pages are open on phones. Close one and try again")
	}
	if p.views == nil {
		p.views = map[string]*pageView{}
	}
	ctx, cancel := context.WithCancel(ctx)
	v := &pageView{cancel: cancel, done: make(chan struct{})}
	p.views[paneID] = v
	return ctx, func() {
		cancel()
		p.mu.Lock()
		delete(p.views, paneID)
		p.mu.Unlock()
		close(v.done)
	}, nil
}

// end stops the view of a pane, if there is one, and waits until it has let go.
func (p *pageViews) end(paneID string) {
	p.mu.Lock()
	v := p.views[paneID]
	p.mu.Unlock()
	if v != nil {
		v.cancel()
		<-v.done
	}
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
		p := Page{ID: o.ID, Kind: "html", Pane: string(agterm.PaneLeft), Title: o.Title, Hidden: o.Hidden}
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
