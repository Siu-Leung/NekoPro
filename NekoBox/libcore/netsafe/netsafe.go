// Package netsafe classifies IP addresses for outbound-request safety checks
// (redirect guards, STUN follow-up validation, probe target selection).
package netsafe

import "net/netip"

var (
	nat64WellKnown  = netip.MustParsePrefix("64:ff9b::/96")   // RFC 6052
	nat64LocalUse   = netip.MustParsePrefix("64:ff9b:1::/48") // RFC 8215
	sixToFour       = netip.MustParsePrefix("2002::/16")      // RFC 3056
	ipv4Compatible  = netip.MustParsePrefix("::/96")          // RFC 4291 (deprecated)
	siteLocal       = netip.MustParsePrefix("fec0::/10")      // RFC 3879 (deprecated)
	discardOnly     = netip.MustParsePrefix("100::/64")       // RFC 6666
	documentation6  = netip.MustParsePrefix("2001:db8::/32")  // RFC 3849
	cgnat           = netip.MustParsePrefix("100.64.0.0/10")  // RFC 6598
	benchmarkFakeIP = netip.MustParsePrefix("198.18.0.0/15")  // RFC 2544 / sing-box FakeIP
)

// EmbeddedIPv4 returns the IPv4 address carried inside an IPv6 address that
// translates to IPv4 at a fixed, decodable position: NAT64 well-known prefix
// 64:ff9b::/96, 6to4 2002::/16, and IPv4-compatible ::/96. IPv4-mapped
// addresses are not included; callers are expected to Unmap first.
func EmbeddedIPv4(addr netip.Addr) (netip.Addr, bool) {
	if !addr.Is6() || addr.Is4In6() {
		return netip.Addr{}, false
	}
	b := addr.As16()
	switch {
	case nat64WellKnown.Contains(addr), ipv4Compatible.Contains(addr):
		return netip.AddrFrom4([4]byte{b[12], b[13], b[14], b[15]}), true
	case sixToFour.Contains(addr):
		return netip.AddrFrom4([4]byte{b[2], b[3], b[4], b[5]}), true
	}
	return netip.Addr{}, false
}

// IsPublicUnicast reports whether addr is a globally routable unicast address
// that is safe to dial on behalf of an untrusted origin. IPv6 transition
// addresses are judged by the IPv4 address they translate to; prefixes whose
// embedding cannot be decoded reliably (local-use NAT64) are rejected.
func IsPublicUnicast(addr netip.Addr) bool {
	if !addr.IsValid() {
		return false
	}
	addr = addr.Unmap()
	if addr.IsLoopback() || addr.IsPrivate() || addr.IsLinkLocalUnicast() ||
		addr.IsLinkLocalMulticast() || addr.IsInterfaceLocalMulticast() ||
		addr.IsMulticast() || addr.IsUnspecified() {
		return false
	}
	if addr.Is4() {
		b := addr.As4()
		// 0.0.0.0/8 and reserved/broadcast >= 224.0.0.0/3.
		if b[0] == 0 || b[0] >= 224 {
			return false
		}
		return !cgnat.Contains(addr) && !benchmarkFakeIP.Contains(addr)
	}
	if ipv4Compatible.Contains(addr) {
		// Deprecated; never a legitimate public destination.
		return false
	}
	if v4, ok := EmbeddedIPv4(addr); ok {
		return IsPublicUnicast(v4)
	}
	if nat64LocalUse.Contains(addr) || siteLocal.Contains(addr) ||
		discardOnly.Contains(addr) || documentation6.Contains(addr) {
		return false
	}
	return true
}
