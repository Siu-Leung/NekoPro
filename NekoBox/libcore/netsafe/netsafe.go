// Package netsafe classifies IP addresses for outbound-request safety checks
// (redirect guards, STUN follow-up validation, probe target selection).
package netsafe

import "net/netip"

var (
	nat64WellKnown    = netip.MustParsePrefix("64:ff9b::/96")    // RFC 6052
	nat64LocalUse     = netip.MustParsePrefix("64:ff9b:1::/48")  // RFC 8215
	sixToFour         = netip.MustParsePrefix("2002::/16")       // RFC 3056
	ipv4Compatible    = netip.MustParsePrefix("::/96")           // RFC 4291 (deprecated)
	ipv4Translated    = netip.MustParsePrefix("::ffff:0:0:0/96") // RFC 2765 SIIT
	siteLocal         = netip.MustParsePrefix("fec0::/10")       // RFC 3879 (deprecated)
	discardOnly       = netip.MustParsePrefix("100::/64")        // RFC 6666
	teredo            = netip.MustParsePrefix("2001::/32")       // RFC 4380
	benchmarking6     = netip.MustParsePrefix("2001:2::/48")     // RFC 5180
	orchidV1          = netip.MustParsePrefix("2001:10::/28")    // RFC 4843
	orchidV2          = netip.MustParsePrefix("2001:20::/28")    // RFC 7343
	documentation6    = netip.MustParsePrefix("2001:db8::/32")   // RFC 3849
	documentation6New = netip.MustParsePrefix("3fff::/20")       // RFC 9637
	cgnat             = netip.MustParsePrefix("100.64.0.0/10")   // RFC 6598
	ietfProtocol4     = netip.MustParsePrefix("192.0.0.0/24")    // RFC 6890
	benchmarkFakeIP   = netip.MustParsePrefix("198.18.0.0/15")   // RFC 2544 / sing-box FakeIP
)

// EmbeddedIPv4 returns the IPv4 address carried inside an IPv6 address that
// translates to IPv4 at a fixed, decodable position: NAT64 well-known prefix
// 64:ff9b::/96 and 6to4 2002::/16. Deprecated IPv4-compatible (::/96),
// zone-scoped IPv6, and IPv4-mapped addresses are not decoded; callers are
// expected to Unmap first.
func EmbeddedIPv4(addr netip.Addr) (netip.Addr, bool) {
	if !addr.Is6() || addr.Is4In6() || addr.Zone() != "" {
		return netip.Addr{}, false
	}
	b := addr.As16()
	switch {
	case nat64WellKnown.Contains(addr):
		return netip.AddrFrom4([4]byte{b[12], b[13], b[14], b[15]}), true
	case sixToFour.Contains(addr):
		return netip.AddrFrom4([4]byte{b[2], b[3], b[4], b[5]}), true
	}
	return netip.Addr{}, false
}

// IsPublicUnicast reports whether addr is a globally routable unicast address
// that is safe to dial on behalf of an untrusted origin. Interface-scoped
// (zoned) IPv6 addresses are rejected unconditionally because Go's
// netip.Prefix.Contains and netip.Addr.IsUnspecified ignore/mismatch zoned
// addresses and zoned destinations are never globally routable.
func IsPublicUnicast(addr netip.Addr) bool {
	if !addr.IsValid() || addr.Zone() != "" {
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
		return !cgnat.Contains(addr) && !ietfProtocol4.Contains(addr) && !benchmarkFakeIP.Contains(addr)
	}
	if ipv4Compatible.Contains(addr) || ipv4Translated.Contains(addr) {
		// Deprecated/translated IPv4-in-IPv6 prefixes; never a legitimate public destination.
		return false
	}
	if v4, ok := EmbeddedIPv4(addr); ok {
		return IsPublicUnicast(v4)
	}
	if nat64LocalUse.Contains(addr) || siteLocal.Contains(addr) ||
		discardOnly.Contains(addr) || teredo.Contains(addr) ||
		benchmarking6.Contains(addr) || orchidV1.Contains(addr) ||
		orchidV2.Contains(addr) || documentation6.Contains(addr) ||
		documentation6New.Contains(addr) {
		return false
	}
	return true
}
