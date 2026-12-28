package netsafe

import (
	"net/netip"
	"testing"
)

func TestIsPublicUnicast(t *testing.T) {
	public := []string{
		"1.1.1.1", "8.8.8.8", "223.5.5.5", "198.51.100.2", "100.63.255.255", "100.128.0.1",
		"::ffff:1.1.1.1",
		"2606:4700:4700::1111", "2001:4860:4860::8888",
		"64:ff9b::101:101", // NAT64 of 1.1.1.1 (DNS64 networks)
		"2002:101:101::1",  // 6to4 of 1.1.1.1
		"2001:db9::1",      // just outside documentation prefix
		"100:0:0:1::1",     // just outside discard-only /64
		"64:ff9b:2::1",     // outside local-use NAT64 /48
	}
	forbidden := []string{
		"0.0.0.0", "0.1.2.3", "127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.1",
		"169.254.1.1", "100.64.0.1", "100.127.255.255", "198.18.0.1", "198.19.255.254",
		"224.0.0.1", "240.0.0.1", "255.255.255.255",
		"::ffff:127.0.0.1", "::ffff:198.18.0.9",
		"::", "::1", "fe80::1", "fc00::1", "fd12:3456::1", "ff02::1", "ff01::1",
		"64:ff9b::7f00:1",    // NAT64 of 127.0.0.1
		"64:ff9b::a00:1",     // NAT64 of 10.0.0.1
		"64:ff9b::c612:1",    // NAT64 of FakeIP 198.18.0.1
		"64:ff9b:1::101:101", // local-use NAT64: embedding not decodable
		"2002:7f00:1::1",     // 6to4 of 127.0.0.1
		"2002:c0a8:101::1",   // 6to4 of 192.168.1.1
		"::7f00:1",           // IPv4-compatible 127.0.0.1
		"::101:101",          // IPv4-compatible (deprecated) even for public v4
		"fec0::1", "feff::1", // site-local fec0::/10
		"100::1", // discard-only
		"2001:db8::1", "2001:db8:ffff::1",
		// Zoned IPv6 literals must never bypass prefix or unspecified checks
		"::%lo", "::1%lo", "fe80::1%wlan0", "fc00::1%wlan0",
		"64:ff9b::127.0.0.1%wlan0", "64:ff9b::10.0.0.1%wlan0", "64:ff9b:1::10.0.0.1%wlan0",
		"2002:7f00:1::1%lo", "::127.0.0.1%lo", "fec0::1%wlan0", "100::1%lo", "2001:db8::1%lo",
		"2606:4700::1%wlan0",
	}
	for _, s := range public {
		if !IsPublicUnicast(netip.MustParseAddr(s)) {
			t.Errorf("IsPublicUnicast(%s) = false, want true", s)
		}
	}
	for _, s := range forbidden {
		if IsPublicUnicast(netip.MustParseAddr(s)) {
			t.Errorf("IsPublicUnicast(%s) = true, want false", s)
		}
	}
	if IsPublicUnicast(netip.Addr{}) {
		t.Error("invalid address must not be public")
	}
}

func TestEmbeddedIPv4(t *testing.T) {
	cases := map[string]string{
		"64:ff9b::7f00:1": "127.0.0.1",
		"2002:c0a8:101::": "192.168.1.1",
	}
	for in, want := range cases {
		got, ok := EmbeddedIPv4(netip.MustParseAddr(in))
		if !ok || got.String() != want {
			t.Errorf("EmbeddedIPv4(%s) = (%v, %v), want %s", in, got, ok, want)
		}
	}
	for _, in := range []string{
		"2606:4700::1",
		"::ffff:1.1.1.1",
		"1.1.1.1",
		"64:ff9b:1::1",
		"::a00:1",
		"::1.1.1.1",
		"64:ff9b::127.0.0.1%wlan0",
		"2002:7f00:1::1%lo",
	} {
		if _, ok := EmbeddedIPv4(netip.MustParseAddr(in)); ok {
			t.Errorf("EmbeddedIPv4(%s) unexpectedly decoded", in)
		}
	}
}
