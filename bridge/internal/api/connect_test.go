package api

import (
	"bufio"
	"context"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"net"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/isachivka/agterm-remote/bridge/internal/agterm"
	"github.com/isachivka/agterm-remote/bridge/internal/agterm/agtermtest"
	"github.com/isachivka/agterm-remote/bridge/internal/ptysize"
	"github.com/isachivka/agterm-remote/bridge/internal/zmxhold/zmxholdtest"
)

const patience = 5 * time.Second

// viewing is a phone that has one page of this machine open over the left pane.
func viewing(t *testing.T, h *Handler, fake *agtermtest.Fake, ctx context.Context, address string) (*bufio.Scanner, net.Conn) {
	t.Helper()
	fake.Stream(func(_ agtermtest.Request, conn net.Conn) {
		in := bufio.NewScanner(conn)
		in.Scan() // the hello
		fmt.Fprintln(conn, `{"gen":1,"rev":0,"kind":"hello","hello":{"kinds":["lead.report","offer.id","asks.only","pending.snapshot","page.request","page.rejected","page.close","page.closed","page.command","page.state","page.forward"]}}`)
		in.Scan() // the lead
		fmt.Fprintln(conn, `{"gen":1,"rev":1,"kind":"page.request","page":{"page":"P","offer":3,"token":"T","source":{"forwarded":{"_0":"http://`+address+`/"}}}}`)
		for in.Scan() {
		}
	})
	mine, theirs := net.Pipe()
	t.Cleanup(func() { mine.Close() })
	_ = mine.SetDeadline(time.Now().Add(patience))
	go h.Stream(ctx, Request{Verb: VerbPageView, Session: pagesSession, Kinds: []string{"page.forward"}}, theirs,
		func(r Response) error { return json.NewEncoder(theirs).Encode(r) })
	in := bufio.NewScanner(mine)
	if !in.Scan() || !strings.Contains(in.Text(), `"ok":true`) {
		t.Fatalf("the view was refused: %s", in.Text())
	}
	for in.Scan() {
		if strings.Contains(in.Text(), "page.request") {
			return in, mine
		}
	}
	t.Fatal("the page never came")
	return nil, nil
}

// connect asks for a connection of the page and returns the bridge's answer and the phone's end.
func connect(t *testing.T, h *Handler, ctx context.Context, req Request) (Response, net.Conn, *bufio.Reader) {
	t.Helper()
	mine, theirs := net.Pipe()
	t.Cleanup(func() { mine.Close() })
	_ = mine.SetDeadline(time.Now().Add(patience))
	req.Verb = VerbPageConnect
	go h.Stream(ctx, req, theirs, func(r Response) error { return json.NewEncoder(theirs).Encode(r) })
	in := bufio.NewReader(mine)
	line, err := in.ReadString('\n')
	if err != nil {
		t.Fatal(err)
	}
	var got Response
	if err := json.Unmarshal([]byte(line), &got); err != nil {
		t.Fatal(err)
	}
	return got, mine, in
}

func TestAPageOfThisMacIsConnectedForThePhoneThatHasItOpen(t *testing.T) {
	d := zmxholdtest.StartProto(t, 1)
	fake, h := pagesFake(t, d, false)
	h.ptySize = func(int) (ptysize.Size, error) { return ptysize.Size{Rows: 56, Cols: 164}, nil }
	h.EnablePages(func() []*x509.Certificate { return []*x509.Certificate{{Raw: []byte("mine")}, {Raw: []byte("other")}} })
	if !h.Streams(VerbPageConnect) {
		t.Fatal("the verb is not served")
	}
	service, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close()
	go func() {
		for {
			c, err := service.Accept()
			if err != nil {
				return
			}
			go func() {
				line, _ := bufio.NewReader(c).ReadString('\n')
				fmt.Fprint(c, "echo ", line)
			}()
		}
	}()
	mine := WithPhone(context.Background(), []byte("mine"))
	page := Request{Session: pagesSession, Pane: "left", Page: "P", Offer: 3}

	if got, _, _ := connect(t, h, mine, page); got.OK {
		t.Fatal("connected with no view open")
	}
	go func() {
		d.AwaitFrames(t, 2)
		d.Send(t, 0, 23, []byte{1, 0, 0, 0, 1, 0, 0, 0}) // the lead is granted
	}()
	_, view := viewing(t, h, fake, mine, service.Addr().String())

	got, c, in := connect(t, h, mine, page)
	if !got.OK {
		t.Fatalf("refused: %s", got.Error)
	}
	fmt.Fprintln(c, "hello")
	if line, _ := in.ReadString('\n'); line != "echo hello\n" {
		t.Errorf("got %q", line)
	}

	for why, try := range map[string]struct {
		ctx context.Context
		req Request
	}{
		"another paired phone": {WithPhone(context.Background(), []byte("other")), page},
		"an unpaired phone":    {WithPhone(context.Background(), []byte("gone")), page},
		"the other pane":       {mine, Request{Session: pagesSession, Pane: "right", Page: "P", Offer: 3}},
		"another page":         {mine, Request{Session: pagesSession, Pane: "left", Page: "Q", Offer: 3}},
		"another offer":        {mine, Request{Session: pagesSession, Pane: "left", Page: "P", Offer: 2}},
		"no session":           {mine, Request{Session: "active", Page: "P", Offer: 3}},
	} {
		if got, _, _ := connect(t, h, try.ctx, try.req); got.OK || got.Error == "" {
			t.Errorf("%s: %+v", why, got)
		}
	}

	_ = view.Close()
	if _, err := in.ReadByte(); err == nil {
		t.Error("the connection outlived the view")
	}
	for until := time.Now().Add(patience); ; time.Sleep(time.Millisecond) {
		if got, _, _ := connect(t, h, mine, page); !got.OK {
			break
		} else if time.Now().After(until) {
			t.Fatal("the page is still reachable after the view")
		}
	}
}

func TestConnectingIsAbsentUntilPagesAreTurnedOn(t *testing.T) {
	h := New(agterm.New(filepath.Join(t.TempDir(), "none")), "")
	if h.Streams(VerbPageConnect) {
		t.Error("served by a bridge started without -pages")
	}
	if got := h.Handle(context.Background(), Request{Verb: VerbPageConnect}); got.Error != "unknown verb" {
		t.Errorf("refusal = %q", got.Error)
	}
}
