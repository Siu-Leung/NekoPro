//go:build linux

package procfs

import (
	"net"
	"net/netip"
	"os"
	"syscall"
	"testing"

	N "github.com/sagernet/sing/common/network"
)

// dualStackConnect creates an AF_INET6 socket with IPV6_V6ONLY=0 (Android's
// Java/OkHttp/Bionic default) and connects it to ::ffff:127.0.0.1:port so the
// kernel records it in tcp6/udp6 with 16-byte IPv4-mapped local and remote.
func dualStackConnect(t *testing.T, sockType, proto, port int) uint16 {
	t.Helper()
	fd, err := syscall.Socket(syscall.AF_INET6, sockType, proto)
	if err != nil {
		t.Skipf("AF_INET6 unavailable: %v", err)
	}
	t.Cleanup(func() { syscall.Close(fd) })
	if err := syscall.SetsockoptInt(fd, syscall.IPPROTO_IPV6, syscall.IPV6_V6ONLY, 0); err != nil {
		t.Skipf("IPV6_V6ONLY=0 unsupported: %v", err)
	}
	sa := &syscall.SockaddrInet6{Port: port, Addr: [16]byte{10: 0xff, 11: 0xff, 12: 127, 15: 1}}
	if err := syscall.Connect(fd, sa); err != nil {
		t.Fatalf("connect: %v", err)
	}
	lsa, err := syscall.Getsockname(fd)
	if err != nil {
		t.Fatalf("getsockname: %v", err)
	}
	return uint16(lsa.(*syscall.SockaddrInet6).Port)
}

func TestResolveSocketDualStackConnected(t *testing.T) {
	if _, err := os.Stat("/proc/net/tcp6"); err != nil {
		t.Skip("no /proc/net/tcp6")
	}
	loopback := netip.MustParseAddr("127.0.0.1")
	wantUID := int32(os.Getuid())

	t.Run("tcp", func(t *testing.T) {
		ln, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
		if err != nil {
			t.Fatal(err)
		}
		defer ln.Close()
		accepted := make(chan net.Conn, 1)
		go func() {
			c, err := ln.Accept()
			if err == nil {
				accepted <- c
			}
		}()
		serverPort := ln.Addr().(*net.TCPAddr).Port
		localPort := dualStackConnect(t, syscall.SOCK_STREAM, syscall.IPPROTO_TCP, serverPort)
		c := <-accepted
		defer c.Close()

		src := netip.AddrPortFrom(loopback, localPort)
		dst := netip.AddrPortFrom(loopback, uint16(serverPort))
		if got := ResolveSocketByProcSearch(N.NetworkTCP, src, dst); got != wantUID {
			t.Fatalf("dual-stack TCP uid = %d, want %d", got, wantUID)
		}
		if got := ResolveSocketByProcSearch(N.NetworkTCP, src, netip.AddrPortFrom(loopback, uint16(serverPort)+1)); got != -1 {
			t.Fatalf("dual-stack TCP with foreign remote uid = %d, want -1", got)
		}
	})

	t.Run("udp", func(t *testing.T) {
		pc, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
		if err != nil {
			t.Fatal(err)
		}
		defer pc.Close()
		serverPort := pc.LocalAddr().(*net.UDPAddr).Port
		localPort := dualStackConnect(t, syscall.SOCK_DGRAM, syscall.IPPROTO_UDP, serverPort)

		src := netip.AddrPortFrom(loopback, localPort)
		dst := netip.AddrPortFrom(loopback, uint16(serverPort))
		if got := ResolveSocketByProcSearch(N.NetworkUDP, src, dst); got != wantUID {
			t.Fatalf("dual-stack UDP uid = %d, want %d", got, wantUID)
		}
	})
}
