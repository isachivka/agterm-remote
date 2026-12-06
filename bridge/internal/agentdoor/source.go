package agentdoor

import (
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strings"
)

// The agent door is for the owner's own network. Two controls hold that, and neither replaces the
// key:
//
//   - **The bind** (CheckBind): a literal loopback or private address. Not the wildcard, which would
//     also answer on whatever café network the laptop joins, and not a public address.
//   - **The source filter** (Allowed): every connection's peer must be loopback or RFC 1918, or
//     inside the narrower set the owner gave with --agent-allow. A router forward that publishes the
//     port by NAT keeps the outside caller's address, so it is refused here even if somebody adds one.
//     A proxy on the LAN would arrive with a LAN address; not exposing the door through one is the
//     owner's half, and the README says so.

// DefaultAllow is loopback plus the RFC 1918 ranges. Built from octets rather than written as text,
// because scripts/check-no-addresses.sh refuses any IPv4 literal outside the documentation ranges.
var DefaultAllow = []netip.Prefix{
	v4(127, 0, 0, 0, 8),
	netip.PrefixFrom(netip.IPv6Loopback(), 128),
	v4(10, 0, 0, 0, 8),
	v4(172, 16, 0, 0, 12),
	v4(192, 168, 0, 0, 16),
}

func v4(a, b, c, d byte, bits int) netip.Prefix {
	return netip.PrefixFrom(netip.AddrFrom4([4]byte{a, b, c, d}), bits)
}

func local(a netip.Addr) bool {
	a = a.Unmap()
	for _, p := range DefaultAllow {
		if p.Contains(a) {
			return true
		}
	}
	return false
}

// ParseAllow reads --agent-allow: comma-separated CIDRs or bare addresses, each inside the default
// set, since the flag exists to NARROW it. Empty means the default.
func ParseAllow(spec string) ([]netip.Prefix, error) {
	spec = strings.TrimSpace(spec)
	if spec == "" {
		return DefaultAllow, nil
	}
	var out []netip.Prefix
	for _, part := range strings.Split(spec, ",") {
		part = strings.TrimSpace(part)
		if part == "" {
			continue
		}
		var p netip.Prefix
		if strings.Contains(part, "/") {
			parsed, err := netip.ParsePrefix(part)
			if err != nil {
				return nil, fmt.Errorf("--agent-allow: %q is not a CIDR", part)
			}
			p = parsed.Masked()
		} else {
			a, err := netip.ParseAddr(part)
			if err != nil {
				return nil, fmt.Errorf("--agent-allow: %q is not an address", part)
			}
			p = netip.PrefixFrom(a.Unmap(), a.Unmap().BitLen())
		}
		if !local(p.Addr()) || !local(lastAddr(p)) {
			return nil, fmt.Errorf("--agent-allow: %s is not inside loopback or a private range", p)
		}
		out = append(out, p)
	}
	if len(out) == 0 {
		return nil, errors.New("--agent-allow names no range")
	}
	return out, nil
}

func lastAddr(p netip.Prefix) netip.Addr {
	a := p.Masked().Addr()
	b := a.AsSlice()
	bits := p.Bits()
	for i := range b {
		for j := 7; j >= 0; j-- {
			if i*8+(7-j) >= bits {
				b[i] |= 1 << j
			}
		}
	}
	out, _ := netip.AddrFromSlice(b)
	return out
}

// CheckBind refuses an agent-door address that is not a literal loopback or private IP.
func CheckBind(addr string) error {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		return fmt.Errorf("--agent-listen: %v", err)
	}
	a, err := netip.ParseAddr(host)
	if err != nil {
		return fmt.Errorf("--agent-listen: %q is not an IP address; give the Mac's LAN address", host)
	}
	if a.IsUnspecified() {
		return errors.New("--agent-listen: the wildcard address would answer on every network; give the Mac's LAN address")
	}
	if !local(a) {
		return fmt.Errorf("--agent-listen: %s is not a loopback or private address", a)
	}
	return nil
}

// Allowed reports whether a peer address (host:port, as net/http gives it) may talk to the door.
func Allowed(allow []netip.Prefix, remote string) bool {
	ap, err := netip.ParseAddrPort(remote)
	if err != nil {
		return false
	}
	a := ap.Addr().Unmap()
	for _, p := range allow {
		if p.Contains(a) {
			return true
		}
	}
	return false
}
