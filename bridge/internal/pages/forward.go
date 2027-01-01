package pages

import (
	"context"
	"errors"
	"io"
	"net"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	// maxTunnels is the connections one view's pages may hold at once. A web view opens six to a host;
	// the rest is room for two pages and for connections that are just going.
	maxTunnels = 16
	// dialTimeout is for a service on this machine, which answers at once or not at all.
	dialTimeout = 5 * time.Second
)

// Forwards connects a phone to the pages agterm shows from an address of this Mac, which the phone
// cannot reach by itself.
//
// # What the phone can reach
//
// One address per page, the one agterm offered to this view, and only while the offer is in force. The
// phone names the page and the offer. It never names a host or a port, so there is nothing for a
// phone to aim: no other service of this Mac, and nothing else on its network.
//
// Everything ends with the view: a page that closes, moves or is offered again takes its connections
// with it, and so does a phone that left or was unpaired.
type Forwards struct {
	mu      sync.Mutex
	shown   map[string]forward
	tunnels map[*Tunnel]string
	closed  bool
}

type forward struct {
	offer     int
	addresses []string
}

// NewForwards is the connections of one view, which ends them.
func NewForwards() *Forwards {
	return &Forwards{shown: map[string]forward{}, tunnels: map[*Tunnel]string{}}
}

// show makes the page's address reachable, in place of what an earlier offer of it allowed.
func (f *Forwards) show(page string, offer int, address string) {
	f.hide(page)
	f.mu.Lock()
	defer f.mu.Unlock()
	if !f.closed {
		f.shown[page] = forward{offer: offer, addresses: loopback(address)}
	}
}

// hide ends what the page had open.
func (f *Forwards) hide(page string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	delete(f.shown, page)
	for t, of := range f.tunnels {
		if of == page {
			t.cut()
		}
	}
}

func (f *Forwards) close() {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.closed = true
	clear(f.shown)
	for t := range f.tunnels {
		t.cut()
	}
}

// Open connects to the address of a page that is shown now. The caller must Carry or Close the tunnel.
func (f *Forwards) Open(ctx context.Context, page string, offer int) (*Tunnel, error) {
	ctx, cancel := context.WithTimeout(ctx, dialTimeout)
	defer cancel()
	t := &Tunnel{of: f, over: make(chan struct{})}
	f.mu.Lock()
	to, ok := f.shown[page]
	switch {
	case !ok || to.offer != offer:
		f.mu.Unlock()
		return nil, errors.New("that page is no longer open on this phone")
	case len(to.addresses) == 0:
		f.mu.Unlock()
		return nil, errors.New("only plain http pages of this Mac can be opened on a phone")
	case len(f.tunnels) >= maxTunnels:
		f.mu.Unlock()
		return nil, errors.New("that page has too many connections open")
	}
	f.tunnels[t] = page
	f.mu.Unlock()

	var d net.Dialer
	for _, address := range to.addresses {
		if mac, err := d.DialContext(ctx, "tcp", address); err == nil {
			t.mac = mac
			return t, nil
		}
	}
	t.Close()
	return nil, errors.New("nothing answers at that page's address on the Mac")
}

// Tunnel is one connection of a page.
type Tunnel struct {
	of   *Forwards
	mac  net.Conn
	once sync.Once
	over chan struct{}
}

func (t *Tunnel) cut() { t.once.Do(func() { close(t.over) }) }

// Close gives the tunnel back.
func (t *Tunnel) Close() {
	t.cut()
	if t.mac != nil {
		_ = t.mac.Close()
	}
	t.of.mu.Lock()
	delete(t.of.tunnels, t)
	t.of.mu.Unlock()
}

// Carry passes bytes both ways until either end closes or the page is no longer shown. It owns phone
// and closes it. Nothing is read into the bytes: what they mean is between the page and its server.
//
// There is no idle limit. A page waits for its server's next event for as long as it is open, and the
// view has a limit of its own for a phone that vanished.
func (t *Tunnel) Carry(phone net.Conn) {
	_ = phone.SetDeadline(time.Time{})
	var both sync.WaitGroup
	both.Add(2)
	pipe := func(to, from net.Conn) {
		defer both.Done()
		_, _ = io.Copy(to, from)
		t.cut()
	}
	go pipe(t.mac, phone)
	go pipe(phone, t.mac)
	<-t.over
	t.Close()
	_ = phone.Close()
	both.Wait()
}

// loopback is where a page's address leads on this Mac, or nothing when it is not a plain http address
// of this Mac. "localhost" is not looked up: a name server has no say in where a phone may go.
func loopback(address string) []string {
	u, err := url.Parse(address)
	if err != nil || u.Scheme != "http" {
		return nil
	}
	port := u.Port()
	if port == "" {
		port = "80"
	}
	if n, err := strconv.Atoi(port); err != nil || n < 1 || n > 65535 {
		return nil
	}
	switch host := strings.ToLower(u.Hostname()); host {
	case "127.0.0.1", "::1":
		return []string{net.JoinHostPort(host, port)}
	case "localhost":
		return []string{net.JoinHostPort("127.0.0.1", port), net.JoinHostPort("::1", port)}
	}
	return nil
}
