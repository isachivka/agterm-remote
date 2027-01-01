package pages

import (
	"bufio"
	"context"
	"fmt"
	"net"
	"strings"
	"testing"
	"time"
)

// echo is a service on this machine that answers each line with itself. Its address comes back, and the
// channel says when a connection to it is over.
func echo(t *testing.T) (string, chan struct{}) {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { l.Close() })
	over := make(chan struct{}, 64)
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			go func() {
				defer func() { c.Close(); over <- struct{}{} }()
				in := bufio.NewReader(c)
				for {
					line, err := in.ReadString('\n')
					if err != nil {
						return
					}
					fmt.Fprint(c, "echo ", line)
				}
			}()
		}
	}()
	return l.Addr().String(), over
}

// carried opens a tunnel and returns the phone's end of it.
func carried(t *testing.T, f *Forwards, page string, offer int) net.Conn {
	t.Helper()
	tunnel, err := f.Open(context.Background(), page, offer)
	if err != nil {
		t.Fatalf("the page's own address was refused: %v", err)
	}
	mine, theirs := net.Pipe()
	t.Cleanup(func() { mine.Close() })
	go tunnel.Carry(theirs)
	return mine
}

func says(t *testing.T, c net.Conn, line string) {
	t.Helper()
	_ = c.SetDeadline(time.Now().Add(wait))
	if _, err := fmt.Fprintln(c, line); err != nil {
		t.Fatal(err)
	}
	if got, err := bufio.NewReader(c).ReadString('\n'); err != nil || got != "echo "+line+"\n" {
		t.Fatalf("got %q, %v", got, err)
	}
}

func awaitCut(t *testing.T, c net.Conn, over chan struct{}) {
	t.Helper()
	_ = c.SetReadDeadline(time.Now().Add(wait))
	if _, err := c.Read(make([]byte, 1)); err == nil || strings.Contains(err.Error(), "timeout") {
		t.Fatalf("the phone's connection is still open: %v", err)
	}
	select {
	case <-over:
	case <-time.After(wait):
		t.Fatal("the connection on the Mac is still open")
	}
}

func TestATunnelCarriesBothWaysAndClosesBothEnds(t *testing.T) {
	address, over := echo(t)
	f := NewForwards()
	f.show("P", 3, "http://"+address+"/")
	c := carried(t, f, "P", 3)
	says(t, c, "hello")
	says(t, c, "again")
	c.Close()
	select {
	case <-over:
	case <-time.After(wait):
		t.Fatal("the service was not told that the phone left")
	}
}

// The request loop leaves its own deadline on the connection, and a page's event stream outlives it.
func TestATunnelOutlivesTheDeadlineItInherits(t *testing.T) {
	address, _ := echo(t)
	f := NewForwards()
	f.show("P", 1, "http://"+address+"/")
	tunnel, err := f.Open(context.Background(), "P", 1)
	if err != nil {
		t.Fatal(err)
	}
	mine, theirs := net.Pipe()
	defer mine.Close()
	_ = theirs.SetDeadline(time.Now().Add(50 * time.Millisecond))
	go tunnel.Carry(theirs)
	time.Sleep(100 * time.Millisecond)
	says(t, mine, "hello")
}

func TestOnlyTheOfferInForceIsReachable(t *testing.T) {
	address, over := echo(t)
	f := NewForwards()
	refused := func(why, page string, offer int) {
		t.Helper()
		if _, err := f.Open(context.Background(), page, offer); err == nil {
			t.Errorf("%s was let through", why)
		}
	}
	refused("a page nobody offered", "P", 3)
	f.show("P", 3, "http://"+address+"/")
	refused("another page", "Q", 3)
	refused("an older offer", "P", 2)

	c := carried(t, f, "P", 3)
	says(t, c, "hello")
	f.show("P", 4, "http://"+address+"/")
	awaitCut(t, c, over)
	refused("an offer that was replaced", "P", 3)

	c = carried(t, f, "P", 4)
	f.hide("P")
	awaitCut(t, c, over)
	refused("a page that closed", "P", 4)

	f.show("P", 5, "http://"+address+"/")
	c = carried(t, f, "P", 5)
	f.close()
	awaitCut(t, c, over)
	refused("a view that ended", "P", 5)
	f.show("P", 6, "http://"+address+"/")
	refused("a page shown after the end", "P", 6)
}

func TestOnlyPlainPagesOfThisMacAreReachable(t *testing.T) {
	address, _ := echo(t)
	_, port, _ := net.SplitHostPort(address)
	for _, url := range []string{
		"https://127.0.0.1:" + port + "/",
		"http://localhost.example:" + port + "/",
		"http://app.localhost:" + port + "/",
		"http://127.0.0." + "2:" + port + "/",
		"http://192.0.2.1:" + port + "/",
		"http://0.0.0.0:" + port + "/",
		"http://127.0.0.1:0/",
		"http://127.0.0.1:99999/",
		"file:///etc/hosts",
		"ws://127.0.0.1:" + port + "/",
		"",
	} {
		f := NewForwards()
		f.show("P", 1, url)
		if tunnel, err := f.Open(context.Background(), "P", 1); err == nil {
			tunnel.Close()
			t.Errorf("%q was let through", url)
		}
	}
	for _, url := range []string{"http://127.0.0.1:" + port, "http://localhost:" + port + "/a?b#c", "http://LOCALHOST:" + port + "/"} {
		f := NewForwards()
		f.show("P", 1, url)
		says(t, carried(t, f, "P", 1), "hello")
	}
	if got := loopback("http://[::1]/"); len(got) != 1 || got[0] != "[::1]:80" {
		t.Errorf("an IPv6 page without a port goes to %v", got)
	}
}

func TestTunnelsOfOneViewAreBounded(t *testing.T) {
	address, _ := echo(t)
	f := NewForwards()
	f.show("P", 1, "http://"+address+"/")
	var first net.Conn
	for i := range maxTunnels {
		c := carried(t, f, "P", 1)
		says(t, c, "hello")
		if i == 0 {
			first = c
		}
	}
	if _, err := f.Open(context.Background(), "P", 1); err == nil {
		t.Fatal("the bound is not held")
	}
	first.Close()
	for until := time.Now().Add(wait); ; time.Sleep(time.Millisecond) {
		if tunnel, err := f.Open(context.Background(), "P", 1); err == nil {
			tunnel.Close()
			return
		} else if time.Now().After(until) {
			t.Fatalf("a closed connection still counts: %v", err)
		}
	}
}

// The view and the page's own connections are one thing to the person: it is gone when they leave.
func TestAForwardedPageIsReachableWhileTheViewShowsIt(t *testing.T) {
	address, over := echo(t)
	r := start(t, allKinds+`,"page.forward"`)
	r.led(t)
	r.present.send(t, `{"gen":7,"rev":1,"kind":"page.request","page":{"page":"P","offer":3,"token":"secret","source":{"forwarded":{"_0":"http://`+address+`/"}}}}`)
	if m := r.phone.next(t); m["kind"] != "page.request" || !strings.Contains(toJSON(m), address) {
		t.Fatalf("the phone got %v", m)
	}
	c := carried(t, r.forwards, "P", 3)
	says(t, c, "hello")

	r.present.send(t, `{"gen":7,"rev":2,"kind":"page.close","page":{"page":"P"}}`)
	r.phone.next(t)
	awaitCut(t, c, over)

	r.present.send(t, `{"gen":7,"rev":3,"kind":"page.request","page":{"page":"P","offer":4,"token":"secret","source":{"forwarded":{"_0":"http://`+address+`/"}}}}`)
	r.phone.next(t)
	c = carried(t, r.forwards, "P", 4)
	r.phone.send(t, `{"type":"return"}`)
	r.awaitEnd(t, EndReturned)
	awaitCut(t, c, over)
}

// A page the phone loads from its own address is none of this bridge's business to connect.
func TestAnOrdinaryLinkIsNotForwarded(t *testing.T) {
	address, _ := echo(t)
	r := start(t, allKinds)
	r.led(t)
	r.present.send(t, `{"gen":7,"rev":1,"kind":"page.request","page":{"page":"P","offer":3,"token":"secret","source":{"url":{"_0":"http://`+address+`/"}}}}`)
	r.phone.next(t)
	if _, err := r.forwards.Open(context.Background(), "P", 3); err == nil {
		t.Fatal("it was let through")
	}
}
