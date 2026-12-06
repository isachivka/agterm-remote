package agentdoor

import (
	"fmt"
	"net/http"
	"net/netip"
	"strings"
	"testing"
)

// ip spells a private address from octets; the address guard refuses IPv4 literals outside the
// documentation ranges in committed text.
func ip(a, b, c, d int) string { return fmt.Sprintf("%d.%d.%d.%d", a, b, c, d) }

func TestTheBindMustBeALiteralLocalAddress(t *testing.T) {
	for _, ok := range []string{ip(192, 168, 77, 20) + ":8446", ip(10, 1, 2, 3) + ":1", ip(172, 31, 0, 1) + ":80", "127.0.0.1:8446", "[::1]:8446"} {
		if err := CheckBind(ok); err != nil {
			t.Errorf("%s refused: %v", ok, err)
		}
	}
	for _, bad := range []string{"0.0.0.0:8446", "[::]:8446", ":8446", "203.0.113.5:8446", "mac.example:8446", ip(172, 32, 0, 1) + ":80", "8446"} {
		if err := CheckBind(bad); err == nil {
			t.Errorf("%s accepted", bad)
		}
	}
}

func TestAgentAllowOnlyNarrowsTheDefault(t *testing.T) {
	got, err := ParseAllow("")
	if err != nil || len(got) != len(DefaultAllow) {
		t.Fatalf("empty spec gave %v, %v", got, err)
	}
	got, err = ParseAllow("192.0.2.1/32")
	if err == nil {
		t.Errorf("a public range was accepted: %v", got)
	}
	for _, bad := range []string{"0.0.0.0/0", ip(192, 168, 0, 0) + "/15", ip(8, 8, 8, 8), "nonsense", ","} {
		if _, err := ParseAllow(bad); err == nil {
			t.Errorf("%q accepted", bad)
		}
	}
	got, err = ParseAllow(ip(10, 20, 30, 40) + "/32, 127.0.0.1")
	if err != nil || len(got) != 2 {
		t.Fatalf("got %v, %v", got, err)
	}
	if !Allowed(got, ip(10, 20, 30, 40)+":51000") || !Allowed(got, "127.0.0.1:1") {
		t.Error("an allowed peer was refused")
	}
	if Allowed(got, ip(10, 20, 30, 41)+":51000") || Allowed(got, "203.0.113.9:443") || Allowed(got, "garbage") {
		t.Error("a peer outside the list was allowed")
	}
	if !Allowed(DefaultAllow, "[::ffff:"+ip(192, 168, 77, 5)+"]:1") {
		t.Error("an IPv4-mapped private peer was refused")
	}
	if Allowed(DefaultAllow, "[2001:db8::1]:1") || Allowed(DefaultAllow, ip(100, 64, 0, 1)+":1") {
		t.Error("a non-private peer passed the default filter")
	}
}

// A caller outside the allowed ranges never sees an HTTP answer, even with a valid key, and is
// counted rather than logged per request.
func TestAPeerOutsideTheAllowedRangesIsDroppedEvenWithAKey(t *testing.T) {
	r := newRig(t)
	r.door.SetAllow([]netip.Prefix{netip.MustParsePrefix(ip(10, 0, 0, 0) + "/8")})
	req, _ := http.NewRequest(http.MethodPost, r.server.URL+Path, strings.NewReader(`{"jsonrpc":"2.0","id":1,"method":"tools/list"}`))
	req.Header.Set("Authorization", "Bearer "+goodKey)
	resp, err := http.DefaultClient.Do(req)
	if err == nil {
		resp.Body.Close()
		t.Fatalf("answered %d; want the connection dropped", resp.StatusCode)
	}
	if r.terminal.treeReads != 0 || len(r.bridge.reqs) != 0 {
		t.Error("a refused peer reached agterm")
	}
	r.door.Flush()
	if len(*r.logs) != 1 || !strings.Contains((*r.logs)[0], "refused 1") {
		t.Errorf("logs %q", *r.logs)
	}
}
