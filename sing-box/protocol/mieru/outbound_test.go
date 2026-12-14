package mieru

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"os"
	"testing"
	"time"

	C "github.com/metacubex/mihomo/constant"
	"github.com/sagernet/sing-box/adapter"
	boxConstant "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/mihomo_adapter"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

type fakeMieruTransport struct {
	adapter.DNSTransport
	tag           string
	transportType string
}

func (f *fakeMieruTransport) Tag() string { return f.tag }
func (f *fakeMieruTransport) Type() string {
	if f.transportType != "" {
		return f.transportType
	}
	return boxConstant.DNSTypeUDP
}

type fakeMieruTransportMgr struct {
	adapter.DNSTransportManager
	byTag map[string]adapter.DNSTransport
}

func (m *fakeMieruTransportMgr) Transport(tag string) (adapter.DNSTransport, bool) {
	tr, ok := m.byTag[tag]
	return tr, ok
}

func (m *fakeMieruTransportMgr) Default() adapter.DNSTransport { return nil }

type fakeMieruRouter struct {
	adapter.DNSRouter
	lastStrategy boxConstant.DomainStrategy
	lastTag      string
	addrs        []netip.Addr
}

func (r *fakeMieruRouter) Lookup(ctx context.Context, domain string, options adapter.DNSQueryOptions) ([]netip.Addr, error) {
	r.lastStrategy = options.Strategy
	if options.Transport != nil {
		r.lastTag = options.Transport.Tag()
	}
	return r.addrs, nil
}

func TestSingBoxMieruResolverFiltersNetworkAndFailsClosedOnNilTransports(t *testing.T) {
	router := &fakeMieruRouter{
		addrs: []netip.Addr{
			netip.MustParseAddr("198.51.100.22"),
			netip.MustParseAddr("2001:db8::22"),
		},
	}

	// Fail closed if serverTag is set while transports manager is nil.
	broken := &singBoxMieruResolver{
		router:    router,
		serverTag: "dns-group-1",
	}
	if _, err := broken.LookupIP(context.Background(), "ip4", "node.example"); err != os.ErrNotExist {
		t.Fatalf("expected os.ErrNotExist when transports is nil, got %v", err)
	}

	tr := &fakeMieruTransport{tag: "dns-group-1"}
	r := &singBoxMieruResolver{
		router:     router,
		transports: &fakeMieruTransportMgr{byTag: map[string]adapter.DNSTransport{"dns-group-1": tr}},
		serverTag:  "dns-group-1",
	}

	ip4s, err := r.LookupIP(context.Background(), "ip4", "node.example")
	if err != nil || len(ip4s) != 1 || ip4s[0].String() != "198.51.100.22" {
		t.Fatalf("ip4 LookupIP = (%v, %v)", ip4s, err)
	}
	if router.lastStrategy != boxConstant.DomainStrategyIPv4Only || router.lastTag != "dns-group-1" {
		t.Fatalf("unexpected strategy=%v tag=%q", router.lastStrategy, router.lastTag)
	}

	ip6s, err := r.LookupIP(context.Background(), "ip6", "node.example")
	if err != nil || len(ip6s) != 1 || ip6s[0].String() != "2001:db8::22" {
		t.Fatalf("ip6 LookupIP = (%v, %v)", ip6s, err)
	}
	if router.lastStrategy != boxConstant.DomainStrategyIPv6Only {
		t.Fatalf("unexpected strategy=%v", router.lastStrategy)
	}

	fakeIPTr := &fakeMieruTransport{tag: "dns-fakeip", transportType: boxConstant.DNSTypeFakeIP}
	rFake := &singBoxMieruResolver{
		router:     router,
		transports: &fakeMieruTransportMgr{byTag: map[string]adapter.DNSTransport{"dns-fakeip": fakeIPTr}},
		serverTag:  "dns-fakeip",
	}
	if _, err := rFake.LookupIP(context.Background(), "ip4", "node.example"); err != os.ErrNotExist {
		t.Fatalf("expected os.ErrNotExist for FakeIP transport, got %v", err)
	}
}

func TestNormalizeMieruPortRange(t *testing.T) {
	cases := map[string]string{
		"":               "",
		"20000-20100":    "20000-20100",
		"20000:20100":    "20000-20100",
		" 20000 : 20100": "20000-20100",
		" 443 ":          "443",
	}
	for input, want := range cases {
		if got := normalizeMieruPortRange(input); got != want {
			t.Fatalf("normalizeMieruPortRange(%q) = %q, want %q", input, got, want)
		}
	}
}

type blockingCloseProxy struct {
	C.ProxyAdapter
	started chan struct{}
	unblock chan struct{}
}

func (b *blockingCloseProxy) Close() error {
	close(b.started)
	<-b.unblock
	return nil
}

func TestMieruProtectHookLifecycleAndAsyncCloseOrdering(t *testing.T) {
	prevTimeout := mieruCloseTimeout
	mieruCloseTimeout = 25 * time.Millisecond
	t.Cleanup(func() {
		mieruCloseTimeout = prevTimeout
	})

	ctx := service.ContextWithDefaultRegistry(context.Background())
	service.MustRegister[adapter.DNSRouter](ctx, &fakeMieruRouter{})
	service.MustRegister[adapter.DNSTransportManager](ctx, &fakeMieruTransportMgr{})

	opts := option.MieruOutboundOptions{
		ServerOptions: option.ServerOptions{Server: "198.51.100.30", ServerPort: 8443},
		Transport:     "TCP",
		UserName:      "alice",
		Password:      "secret-pass",
	}
	outAdapter, err := NewOutbound(ctx, nil, log.NewNOPFactory().Logger(), "mieru-node", opts)
	if err != nil {
		t.Fatalf("NewOutbound: %v", err)
	}
	out := outAdapter.(*Outbound)

	// 1. NewOutbound alone must NOT register protect hook before Start().
	if mihomo_adapter.HasActiveHookForContext(ctx) {
		t.Fatal("NewOutbound registered protect hook before Start()")
	}

	// 2. Inject a slow-closing proxy to prove Close() keeps the protect hook active
	// until background proxy.Close() actually completes!
	slowProxy := &blockingCloseProxy{
		started: make(chan struct{}),
		unblock: make(chan struct{}),
	}
	out.pool = mihomo_adapter.NewProxyPool(slowProxy, nil)

	scope := adapter.NewScope(ctx, log.NewNOPFactory().Logger())
	if err := out.Start(adapter.StartStateInitialize, scope); err != nil {
		t.Fatalf("Start: %v", err)
	}
	if !mihomo_adapter.HasActiveHookForContext(ctx) {
		t.Fatal("Start(StartStateInitialize) did not install protect hook")
	}

	// Close() will time out after 25ms and return while slowProxy.Close() is still running.
	if err := out.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	<-slowProxy.started

	// Any late DialContext or ListenPacket after Close() must immediately return net.ErrClosed.
	dest := M.ParseSocksaddrHostPort("example.com", 443)
	if _, err := out.DialContext(ctx, N.NetworkTCP, dest); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("DialContext after Close = %v, want net.ErrClosed", err)
	}
	if _, err := out.ListenPacket(ctx, dest); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("ListenPacket after Close = %v, want net.ErrClosed", err)
	}

	// Protect hook MUST remain active while background proxy.Close() is still sending teardown packets!
	if !mihomo_adapter.HasActiveHookForContext(ctx) {
		t.Fatal("Close() released protect hook BEFORE background proxy.Close() finished")
	}

	// Once background proxy.Close() finishes, protect hook must be released promptly.
	close(slowProxy.unblock)
	deadline := time.Now().Add(time.Second)
	for mihomo_adapter.HasActiveHookForContext(ctx) && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if mihomo_adapter.HasActiveHookForContext(ctx) {
		t.Fatal("protect hook was not released after background proxy.Close() completed")
	}
}

type delayedMieruProxy struct {
	C.ProxyAdapter
	started chan struct{}
	retired chan struct{}
	conn    C.Conn
}

func (p *delayedMieruProxy) DialContext(context.Context, *C.Metadata) (C.Conn, error) {
	close(p.started)
	<-p.retired
	return p.conn, nil
}

func (p *delayedMieruProxy) Close() error {
	close(p.retired)
	return nil
}

type lateMieruConn struct {
	C.Conn
	closed bool
}

func (c *lateMieruConn) Close() error {
	c.closed = true
	return nil
}

func TestMieruResetDiscardsLateHandshake(t *testing.T) {
	c := &lateMieruConn{}
	p := &delayedMieruProxy{started: make(chan struct{}), retired: make(chan struct{}), conn: c}
	out := &Outbound{pool: mihomo_adapter.NewProxyPool(p, nil), logger: log.NewNOPFactory().Logger()}
	defer out.Close()
	ctx := context.Background()
	done := make(chan error, 1)
	go func() {
		_, err := out.DialContext(ctx, N.NetworkTCP, M.ParseSocksaddrHostPort("192.0.2.1", 443))
		done <- err
	}()
	<-p.started
	out.InterfaceUpdated(ctx)
	select {
	case err := <-done:
		if !errors.Is(err, net.ErrClosed) || !c.closed {
			t.Fatalf("late handshake: err=%v closed=%v", err, c.closed)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("old client was not retired")
	}
}

func TestHandshakeFailureClassification(t *testing.T) {
	const prefix = "failed to read socks5 connection response from the server: "
	for message, want := range map[string]bool{prefix + "TIMEOUT": true, prefix + "EOF": true, "server returned socks5 error code 4": false, "context canceled": false, "EOF": false} {
		if mieruHandshakeFailure(errors.New(message)) != want {
			t.Errorf("wrong classification for %q", message)
		}
	}
}
