package procfs

import (
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"

	N "github.com/sagernet/sing/common/network"
)

const procHeader = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode"

func procLine(slot int, localHex string, uid int) string {
	return strings.Join([]string{
		"  ", string(rune('0'+slot)) + ":",
		strings.ToUpper(localHex),
		"00000000:0000",
		"01",
		"00000000:00000000",
		"00:00000000",
		"00000000",
		itoa(uid),
		"0",
		"12345",
	}, " ")
}

func itoa(v int) string {
	if v == 0 {
		return "0"
	}
	var buf [20]byte
	i := len(buf)
	for v > 0 {
		i--
		buf[i] = byte('0' + v%10)
		v /= 10
	}
	return string(buf[i:])
}

func TestResolveSocketByProcSearchDualStackAndWildcardUDP(t *testing.T) {
	dir := t.TempDir()
	prevRoot := procNetRoot
	procNetRoot = dir
	t.Cleanup(func() { procNetRoot = prevRoot })

	v4Addr := netip.MustParseAddr("172.19.0.1")
	v4Bytes := v4Addr.As4()
	v4In6Bytes := v4Addr.As16()
	v6Addr := netip.MustParseAddr("fdfe:dcba:9876::1")
	v6Bytes := v6Addr.As16()
	var zero4 [4]byte
	var zero16 [16]byte

	// tcp has only an unrelated socket; tcp6 has an IPv4-mapped IPv6 socket (OkHttp/Chrome dual-stack) on 42001.
	tcpContent := strings.Join([]string{
		procHeader,
		procLine(0, formatProcAddr(v4Bytes[:], 41000), 10010),
	}, "\n") + "\n"
	tcp6Content := strings.Join([]string{
		procHeader,
		procLine(0, formatProcAddr(v4In6Bytes[:], 42001), 10123),
		procLine(1, formatProcAddr(v6Bytes[:], 42002), 10124),
		// Wildcard TCP LISTEN socket must NOT match outbound TCP source lookups.
		procLine(2, formatProcAddr(zero16[:], 42099), 10999),
	}, "\n") + "\n"

	// udp has wildcard 0.0.0.0:53001 (uid 10201) and wildcard 0.0.0.0:53002 (uid 10202);
	// udp6 has exact ::ffff:172.19.0.1:53002 (uid 10299 — must beat wildcard!) and wildcard [::]:53003 (uid 10203).
	udpContent := strings.Join([]string{
		procHeader,
		procLine(0, formatProcAddr(zero4[:], 53001), 10201),
		procLine(1, formatProcAddr(zero4[:], 53002), 10202),
	}, "\n") + "\n"
	udp6Content := strings.Join([]string{
		procHeader,
		procLine(0, formatProcAddr(v4In6Bytes[:], 53002), 10299),
		procLine(1, formatProcAddr(zero16[:], 53003), 10203),
	}, "\n") + "\n"

	for name, body := range map[string]string{
		"tcp":  tcpContent,
		"tcp6": tcp6Content,
		"udp":  udpContent,
		"udp6": udp6Content,
	} {
		if err := os.WriteFile(filepath.Join(dir, name), []byte(body), 0o600); err != nil {
			t.Fatalf("write %s: %v", name, err)
		}
	}

	dst := netip.MustParseAddrPort("1.1.1.1:443")

	// 1. Exact IPv4 TCP in /proc/net/tcp.
	if got := ResolveSocketByProcSearch(N.NetworkTCP, netip.AddrPortFrom(v4Addr, 41000), dst); got != 10010 {
		t.Fatalf("exact IPv4 TCP uid = %d, want 10010", got)
	}
	// 2. Dual-stack IPv4-mapped IPv6 TCP in /proc/net/tcp6.
	if got := ResolveSocketByProcSearch(N.NetworkTCP, netip.AddrPortFrom(v4Addr, 42001), dst); got != 10123 {
		t.Fatalf("dual-stack ::ffff TCP uid = %d, want 10123", got)
	}
	// 3. Pure IPv6 TCP in /proc/net/tcp6.
	if got := ResolveSocketByProcSearch(N.NetworkTCP, netip.AddrPortFrom(v6Addr, 42002), dst); got != 10124 {
		t.Fatalf("IPv6 TCP uid = %d, want 10124", got)
	}
	// 4. Wildcard TCP socket must not match TCP lookup.
	if got := ResolveSocketByProcSearch(N.NetworkTCP, netip.AddrPortFrom(v4Addr, 42099), dst); got != -1 {
		t.Fatalf("wildcard TCP uid = %d, want -1", got)
	}
	// 5. Unconnected IPv4 UDP bound to 0.0.0.0:53001.
	if got := ResolveSocketByProcSearch(N.NetworkUDP, netip.AddrPortFrom(v4Addr, 53001), dst); got != 10201 {
		t.Fatalf("wildcard 0.0.0.0 UDP uid = %d, want 10201", got)
	}
	// 6. Exact ::ffff:172.19.0.1:53002 in udp6 beats wildcard 0.0.0.0:53002 in udp.
	if got := ResolveSocketByProcSearch(N.NetworkUDP, netip.AddrPortFrom(v4Addr, 53002), dst); got != 10299 {
		t.Fatalf("exact ::ffff UDP6 vs wildcard UDP4 uid = %d, want 10299", got)
	}
	// 7. Unconnected dual-stack UDP bound to [::]:53003 queried with IPv4 TUN source OR IPv6 TUN source.
	if got := ResolveSocketByProcSearch(N.NetworkUDP, netip.AddrPortFrom(v4Addr, 53003), dst); got != 10203 {
		t.Fatalf("wildcard [::] UDP6 for IPv4 source uid = %d, want 10203", got)
	}
	if got := ResolveSocketByProcSearch(N.NetworkUDP, netip.AddrPortFrom(v6Addr, 53003), dst); got != 10203 {
		t.Fatalf("wildcard [::] UDP6 for IPv6 source uid = %d, want 10203", got)
	}
}

func TestRC3ProcfsRejectsTimeWaitAndForeignRemoteAndAmbiguousWildcard(t *testing.T) {
	dir := t.TempDir()
	prevRoot := procNetRoot
	procNetRoot = dir
	t.Cleanup(func() { procNetRoot = prevRoot })

	v4 := netip.MustParseAddr("127.0.0.1")
	v4b := v4.As4()
	var z4 [4]byte
	line := func(slot string, localHex, remHex, state string, uid int) string {
		return strings.Join([]string{" " + slot + ":", strings.ToUpper(localHex), strings.ToUpper(remHex), state, "00000000:00000000", "00:00000000", "00000000", itoa(uid), "0", "12345"}, " ")
	}
	r1 := formatProcAddr([]byte{1, 1, 1, 1}, 443)
	r2 := formatProcAddr([]byte{8, 8, 8, 8}, 443)
	body := strings.Join([]string{
		procHeader,
		// Stale TIME_WAIT belonging to UID 10099 to remote 1.1.1.1 on same local port
		line("0", formatProcAddr(v4b[:], 40000), r1, "06", 10099),
		// Live ESTABLISHED belonging to UID 10123 to 8.8.8.8 on same local port
		line("1", formatProcAddr(v4b[:], 40000), r2, "01", 10123),
		// Ambiguous UDP wildcard same port held by two UIDs
		line("2", formatProcAddr(z4[:], 53000), "00000000:0000", "07", 10201),
		line("3", formatProcAddr(z4[:], 53000), "00000000:0000", "07", 10202),
	}, "\n") + "\n"
	for _, name := range []string{"tcp", "tcp6", "udp", "udp6"} {
		_ = os.WriteFile(filepath.Join(dir, name), []byte(body), 0o600)
	}

	src := netip.AddrPortFrom(v4, 40000)
	dst := netip.MustParseAddrPort("8.8.8.8:443")
	if got := ResolveSocketByProcSearch(N.NetworkTCP, src, dst); got != 10123 {
		t.Fatalf("got UID %d, want 10123 (TIME_WAIT UID 10099 must be ignored)", got)
	}
	if got := ResolveSocketByProcSearch(N.NetworkUDP, netip.AddrPortFrom(v4, 53000), netip.MustParseAddrPort("9.9.9.9:53")); got != -1 {
		t.Fatalf("ambiguous wildcard UDP got UID %d, want -1", got)
	}
}
