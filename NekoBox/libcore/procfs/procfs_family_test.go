package procfs

import (
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"

	N "github.com/sagernet/sing/common/network"
)

func procLineRemote(slot int, localHex, remoteHex string, uid int) string {
	return strings.Join([]string{
		"  ", itoa(slot) + ":",
		strings.ToUpper(localHex),
		strings.ToUpper(remoteHex),
		"01",
		"00000000:00000000",
		"00:00000000",
		"00000000",
		itoa(uid),
		"0",
		"12345",
	}, " ")
}

func procHex(addr netip.Addr, port uint16, sixteen bool) string {
	if sixteen {
		b := addr.As16()
		return formatProcAddr(b[:], port)
	}
	b := addr.As4()
	return formatProcAddr(b[:], port)
}

// The remote endpoint must be compared in the address family of the table being
// scanned: 4-byte in tcp/udp, 16-byte (IPv4-mapped for dual-stack sockets) in tcp6/udp6.
func TestResolveSocketRemoteMatchesTableFamily(t *testing.T) {
	src4 := netip.MustParseAddr("10.0.0.2")
	src6 := netip.MustParseAddr("fd00::2")
	rem4 := netip.MustParseAddr("1.1.1.1")
	rem6 := netip.MustParseAddr("2606:4700::1111")
	other4 := netip.MustParseAddrPort("8.8.8.8:443")
	other6 := netip.MustParseAddrPort("[2001:4860::8888]:443")
	zero4 := netip.IPv4Unspecified()
	zero6 := netip.IPv6Unspecified()

	type entry struct {
		table  string // "" (v4) or "6"
		local  netip.Addr
		port   uint16
		remote netip.AddrPort // invalid => wildcard remote
		uid    int
	}
	entries := []entry{
		{"", src4, 40001, netip.AddrPortFrom(rem4, 443), 1001},  // native IPv4
		{"6", src4, 40002, netip.AddrPortFrom(rem4, 443), 1002}, // dual-stack ::ffff:a.b.c.d
		{"6", src6, 40003, netip.AddrPortFrom(rem6, 443), 1003}, // native IPv6
		{"", src4, 40004, netip.AddrPort{}, 1004},               // unconnected IPv4
		{"6", src4, 40005, netip.AddrPort{}, 1005},              // unconnected dual-stack
		{"6", src6, 40006, netip.AddrPort{}, 1006},              // unconnected IPv6
	}

	for _, proto := range []string{N.NetworkTCP, N.NetworkUDP} {
		t.Run(proto, func(t *testing.T) {
			dir := t.TempDir()
			prevRoot := procNetRoot
			procNetRoot = dir
			t.Cleanup(func() { procNetRoot = prevRoot })

			lines := map[string][]string{"": {procHeader}, "6": {procHeader}}
			for i, e := range entries {
				sixteen := e.table == "6"
				remHex := procHex(zero4, 0, false)
				if sixteen {
					remHex = procHex(zero6, 0, true)
				}
				if e.remote.IsValid() {
					remHex = procHex(e.remote.Addr(), e.remote.Port(), sixteen)
				}
				lines[e.table] = append(lines[e.table], procLineRemote(i, procHex(e.local, e.port, sixteen), remHex, e.uid))
			}
			for suffix, body := range lines {
				if err := os.WriteFile(filepath.Join(dir, proto+suffix), []byte(strings.Join(body, "\n")+"\n"), 0o600); err != nil {
					t.Fatal(err)
				}
			}

			cases := []struct {
				name string
				src  netip.AddrPort
				dst  netip.AddrPort
				want int32
			}{
				{"v4 connected", netip.AddrPortFrom(src4, 40001), netip.AddrPortFrom(rem4, 443), 1001},
				{"v4 connected mapped dst", netip.AddrPortFrom(src4, 40001), netip.AddrPortFrom(netip.AddrFrom16(rem4.As16()), 443), 1001},
				{"v4 connected foreign remote", netip.AddrPortFrom(src4, 40001), other4, -1},
				{"dual-stack connected", netip.AddrPortFrom(src4, 40002), netip.AddrPortFrom(rem4, 443), 1002},
				{"dual-stack connected mapped src", netip.AddrPortFrom(netip.AddrFrom16(src4.As16()), 40002), netip.AddrPortFrom(rem4, 443), 1002},
				{"dual-stack connected foreign remote", netip.AddrPortFrom(src4, 40002), other4, -1},
				{"v6 connected", netip.AddrPortFrom(src6, 40003), netip.AddrPortFrom(rem6, 443), 1003},
				{"v6 connected foreign remote", netip.AddrPortFrom(src6, 40003), other6, -1},
				{"v4 wildcard remote", netip.AddrPortFrom(src4, 40004), other4, 1004},
				{"dual-stack wildcard remote", netip.AddrPortFrom(src4, 40005), other4, 1005},
				{"v6 wildcard remote", netip.AddrPortFrom(src6, 40006), other6, 1006},
				{"v4 no destination", netip.AddrPortFrom(src4, 40001), netip.AddrPort{}, 1001},
				{"dual-stack no destination", netip.AddrPortFrom(src4, 40002), netip.AddrPort{}, 1002},
			}
			for _, tc := range cases {
				if got := ResolveSocketByProcSearch(proto, tc.src, tc.dst); got != tc.want {
					t.Errorf("%s: uid = %d, want %d", tc.name, got, tc.want)
				}
			}
		})
	}
}
