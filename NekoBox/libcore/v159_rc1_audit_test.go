package libcore

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"testing"
	"time"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
)

func startMockTCPDNSServer(t *testing.T, answers map[string][]net.IP) (string, func()) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen mock dns: %v", err)
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer c.Close()
				var qLen uint16
				if err := binary.Read(c, binary.BigEndian, &qLen); err != nil || qLen == 0 {
					return
				}
				raw := make([]byte, qLen)
				if _, err := io.ReadFull(c, raw); err != nil {
					return
				}
				var req mDNS.Msg
				if err := req.Unpack(raw); err != nil {
					return
				}
				resp := new(mDNS.Msg)
				resp.SetReply(&req)
				if len(req.Question) > 0 {
					q := req.Question[0]
					if ips, ok := answers[q.Name]; ok {
						for _, ip := range ips {
							if q.Qtype == mDNS.TypeA && ip.To4() != nil {
								resp.Answer = append(resp.Answer, &mDNS.A{
									Hdr: mDNS.RR_Header{Name: q.Name, Rrtype: mDNS.TypeA, Class: mDNS.ClassINET, Ttl: 60},
									A:   ip.To4(),
								})
							} else if q.Qtype == mDNS.TypeAAAA && ip.To4() == nil {
								resp.Answer = append(resp.Answer, &mDNS.AAAA{
									Hdr:  mDNS.RR_Header{Name: q.Name, Rrtype: mDNS.TypeAAAA, Class: mDNS.ClassINET, Ttl: 60},
									AAAA: ip.To16(),
								})
							}
						}
					}
				}
				packed, err := resp.Pack()
				if err != nil {
					return
				}
				_ = binary.Write(c, binary.BigEndian, uint16(len(packed)))
				_, _ = c.Write(packed)
			}(conn)
		}
	}()
	return ln.Addr().String(), func() {
		_ = ln.Close()
		<-done
	}
}

func startMockSocks5Relay(t *testing.T) (string, func()) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen mock socks5: %v", err)
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer c.Close()
				hdr := make([]byte, 2)
				if _, err := io.ReadFull(c, hdr); err != nil || hdr[0] != 5 {
					return
				}
				methods := make([]byte, hdr[1])
				if _, err := io.ReadFull(c, methods); err != nil {
					return
				}
				if _, err := c.Write([]byte{5, 0}); err != nil {
					return
				}
				req := make([]byte, 4)
				if _, err := io.ReadFull(c, req); err != nil || req[0] != 5 || req[1] != 1 {
					return
				}
				var host string
				switch req[3] {
				case 1:
					b := make([]byte, 4)
					if _, err := io.ReadFull(c, b); err != nil {
						return
					}
					host = net.IP(b).String()
				case 3:
					var l [1]byte
					if _, err := io.ReadFull(c, l[:]); err != nil {
						return
					}
					b := make([]byte, l[0])
					if _, err := io.ReadFull(c, b); err != nil {
						return
					}
					host = string(b)
				case 4:
					b := make([]byte, 16)
					if _, err := io.ReadFull(c, b); err != nil {
						return
					}
					host = net.IP(b).String()
				default:
					return
				}
				var port uint16
				if err := binary.Read(c, binary.BigEndian, &port); err != nil {
					return
				}
				targetAddr := net.JoinHostPort(host, string([]byte{}))
				_ = targetAddr
				upstream, err := net.DialTimeout("tcp", net.JoinHostPort(host, itoaPort(port)), 2*time.Second)
				if err != nil {
					_, _ = c.Write([]byte{5, 5, 0, 1, 0, 0, 0, 0, 0, 0})
					return
				}
				defer upstream.Close()
				if _, err := c.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 0}); err != nil {
					return
				}
				go func() {
					_, _ = io.Copy(upstream, c)
					if tc, ok := upstream.(*net.TCPConn); ok {
						_ = tc.CloseWrite()
					}
				}()
				_, _ = io.Copy(c, upstream)
			}(conn)
		}
	}()
	return ln.Addr().String(), func() {
		_ = ln.Close()
		<-done
	}
}

func itoaPort(p uint16) string {
	return netip.AddrPortFrom(netip.AddrFrom4([4]byte{127, 0, 0, 1}), p).String()[len("127.0.0.1:"):]
}

func TestV159Socks5RedirectSSRFClosedWithoutMainInstance(t *testing.T) {
	mainInstanceAccess.Lock()
	prevInstance := mainInstance
	mainInstance = nil
	mainInstanceAccess.Unlock()
	defer func() {
		mainInstanceAccess.Lock()
		mainInstance = prevInstance
		mainInstanceAccess.Unlock()
	}()

	dnsAddr, closeDNS := startMockTCPDNSServer(t, map[string][]net.IP{
		"rebind.example.": {net.ParseIP("127.0.0.1")},
		"dual.example.":   {net.ParseIP("93.184.216.34"), net.ParseIP("::1")},
		"public.example.": {net.ParseIP("93.184.216.34")},
		"empty.example.":  {},
	})
	defer closeDNS()

	socksAddr, closeSocks := startMockSocks5Relay(t)
	defer closeSocks()

	prevServers := socks5RedirectDNSServers
	socks5RedirectDNSServers = []string{dnsAddr}
	defer func() { socks5RedirectDNSServers = prevServers }()

	dialer := &net.Dialer{Timeout: 2 * time.Second}
	ctx := context.Background()

	// 1. Domain resolving to 127.0.0.1 must fail closed with errUnsafeRedirect (even when mainInstance == nil).
	if _, err := resolveSocks5RedirectTarget(ctx, dialer, socksAddr, "rebind.example:443"); !errors.Is(err, errUnsafeRedirect) {
		t.Fatalf("expected errUnsafeRedirect for loopback domain, got %v", err)
	}

	// 2. Dual-stack domain with public A + loopback AAAA must fail closed with errUnsafeRedirect.
	if _, err := resolveSocks5RedirectTarget(ctx, dialer, socksAddr, "dual.example:443"); !errors.Is(err, errUnsafeRedirect) {
		t.Fatalf("expected errUnsafeRedirect for dual-stack loopback AAAA, got %v", err)
	}

	// 3. Domain with empty DNS answer must fail closed with errUnsafeRedirect.
	if _, err := resolveSocks5RedirectTarget(ctx, dialer, socksAddr, "empty.example:443"); !errors.Is(err, errUnsafeRedirect) {
		t.Fatalf("expected errUnsafeRedirect for empty DNS response, got %v", err)
	}

	// 4. Domain resolving strictly to public IP must return validated IP literal target.
	targets, err := resolveSocks5RedirectTarget(ctx, dialer, socksAddr, "public.example:443")
	if err != nil {
		t.Fatalf("expected public domain to succeed, got %v", err)
	}
	if len(targets) != 1 || targets[0] != "93.184.216.34:443" {
		t.Fatalf("unexpected validated targets: %v", targets)
	}

	// 5. Public IP literal succeeds without DNS; private IP literal fails closed.
	if _, err := resolveSocks5RedirectTarget(ctx, dialer, socksAddr, "192.168.1.1:80"); !errors.Is(err, errUnsafeRedirect) {
		t.Fatalf("expected errUnsafeRedirect for private IP literal, got %v", err)
	}
	litTargets, err := resolveSocks5RedirectTarget(ctx, dialer, socksAddr, "93.184.216.34:443")
	if err != nil || len(litTargets) != 1 || litTargets[0] != "93.184.216.34:443" {
		t.Fatalf("expected public IP literal to succeed, got %v, %v", litTargets, err)
	}
}

func TestV159InterfaceMonitorTracksMyInterfacesAndPrefixes(t *testing.T) {
	mon := &interfaceMonitorStub{}
	mon.RegisterMyInterface("tun0")
	mon.RegisterMyInterface("tun0")
	mon.setMyPrefixes([]netip.Prefix{
		netip.MustParsePrefix("172.19.0.1/30"),
		netip.MustParsePrefix("fdfe:dcba:9876::1/126"),
	})

	ifaces := mon.MyInterfaces()
	if len(ifaces) != 1 || ifaces[0] != "tun0" {
		t.Fatalf("unexpected MyInterfaces: %v", ifaces)
	}
	prefixes := mon.MyInterfacePrefixes()
	if len(prefixes) != 2 || !prefixes[0].Contains(netip.MustParseAddr("172.19.0.2")) {
		t.Fatalf("unexpected MyInterfacePrefixes: %v", prefixes)
	}
	_ = mon.Close()
	if len(mon.MyInterfaces()) != 0 || len(mon.MyInterfacePrefixes()) != 0 {
		t.Fatalf("expected Close() to clear interfaces and prefixes")
	}
}

type fakeDNSTransport struct {
	adapter.DNSTransport
	typ string
	tag string
}

func (f *fakeDNSTransport) Type() string { return f.typ }
func (f *fakeDNSTransport) Tag() string  { return f.tag }

type fakeDNSTransportManager struct {
	adapter.DNSTransportManager
	transports []adapter.DNSTransport
	def        adapter.DNSTransport
}

func (m *fakeDNSTransportManager) Transports() []adapter.DNSTransport { return m.transports }
func (m *fakeDNSTransportManager) Transport(tag string) (adapter.DNSTransport, bool) {
	for _, tr := range m.transports {
		if tr.Tag() == tag {
			return tr, true
		}
	}
	return nil, false
}
func (m *fakeDNSTransportManager) Default() adapter.DNSTransport { return m.def }

func TestV159SpeedTestSelectsOnlyRemoteTransport(t *testing.T) {
	localTr := &fakeDNSTransport{typ: C.DNSTypeLocal, tag: "dns-local"}
	directTr := &fakeDNSTransport{typ: C.DNSTypeHTTPS, tag: "dns-direct"}
	fakeIPTr := &fakeDNSTransport{typ: C.DNSTypeFakeIP, tag: "dns-fake"}
	customLocal := &fakeDNSTransport{typ: C.DNSTypeLocal, tag: "custom-local"}

	// Manager with only local/direct/fakeip must return nil instead of leaking direct/local DNS.
	mgrLeak := &fakeDNSTransportManager{
		transports: []adapter.DNSTransport{localTr, directTr, fakeIPTr, customLocal},
		def:        directTr,
	}
	if got := selectSpeedTestRemoteTransport(mgrLeak); got != nil {
		t.Fatalf("expected nil transport when only local/direct/fakeip exist, got %s (%s)", got.Tag(), got.Type())
	}

	// Manager with a remote HTTPS transport selects it cleanly.
	remoteTr := &fakeDNSTransport{typ: C.DNSTypeHTTPS, tag: "dns-remote"}
	mgrOK := &fakeDNSTransportManager{
		transports: []adapter.DNSTransport{localTr, directTr, remoteTr},
		def:        directTr,
	}
	if got := selectSpeedTestRemoteTransport(mgrOK); got != remoteTr {
		t.Fatalf("expected dns-remote, got %v", got)
	}
}
