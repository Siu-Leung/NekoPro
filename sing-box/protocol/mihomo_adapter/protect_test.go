package mihomo_adapter

import (
	"context"
	"errors"
	"net/netip"
	"sync/atomic"
	"testing"

	"github.com/metacubex/mihomo/component/resolver"
	C "github.com/metacubex/mihomo/constant"
	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	boxConstant "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/service"
)

type spyFallbackResolver struct {
	resolver.Resolver
	calls atomic.Int32
}

func (s *spyFallbackResolver) LookupIP(ctx context.Context, host string) ([]netip.Addr, error) {
	s.calls.Add(1)
	return []netip.Addr{netip.MustParseAddr("192.0.2.1")}, nil
}

func (s *spyFallbackResolver) LookupIPv4(ctx context.Context, host string) ([]netip.Addr, error) {
	s.calls.Add(1)
	return []netip.Addr{netip.MustParseAddr("192.0.2.1")}, nil
}

func (s *spyFallbackResolver) LookupIPv6(ctx context.Context, host string) ([]netip.Addr, error) {
	s.calls.Add(1)
	return []netip.Addr{netip.MustParseAddr("2001:db8::1")}, nil
}

func (s *spyFallbackResolver) ExchangeContext(ctx context.Context, m *mDNS.Msg) (*mDNS.Msg, error) {
	s.calls.Add(1)
	return new(mDNS.Msg).SetReply(m), nil
}

type stubDNSTransport struct {
	adapter.DNSTransport
	tag           string
	transportType string
}

func (t *stubDNSTransport) Tag() string { return t.tag }

func (t *stubDNSTransport) Type() string { return t.transportType }

type stubDNSTransportManager struct {
	adapter.DNSTransportManager
	byTag map[string]adapter.DNSTransport
	def   adapter.DNSTransport
}

func (m *stubDNSTransportManager) Transport(tag string) (adapter.DNSTransport, bool) {
	tr, ok := m.byTag[tag]
	return tr, ok
}

func (m *stubDNSTransportManager) Transports() []adapter.DNSTransport {
	list := make([]adapter.DNSTransport, 0, len(m.byTag))
	for _, transport := range m.byTag {
		list = append(list, transport)
	}
	return list
}

func (m *stubDNSTransportManager) Default() adapter.DNSTransport {
	return m.def
}

type stubDNSRouter struct {
	adapter.DNSRouter
	lastTransportTag string
	addrs            []netip.Addr
}

func (r *stubDNSRouter) Lookup(ctx context.Context, domain string, options adapter.DNSQueryOptions) ([]netip.Addr, error) {
	if options.Transport != nil {
		r.lastTransportTag = options.Transport.Tag()
	}
	return r.addrs, nil
}

func (r *stubDNSRouter) Exchange(ctx context.Context, message *mDNS.Msg, options adapter.DNSQueryOptions) (*mDNS.Msg, error) {
	if options.Transport != nil {
		r.lastTransportTag = options.Transport.Tag()
	}
	return new(mDNS.Msg).SetReply(message), nil
}

func TestStrictSingBoxResolverNeverFallsBackWhenRouterUnavailable(t *testing.T) {
	prev := activeDNSRouter.Swap(nil)
	t.Cleanup(func() {
		activeDNSRouter.Store(prev)
	})

	spy := &spyFallbackResolver{}
	r := &singBoxResolver{
		fallback:   spy,
		transports: []string{"dns-remote"},
		strict:     true,
	}

	if _, err := r.LookupIP(context.Background(), "example.com"); !errors.Is(err, resolver.ErrIPNotFound) {
		t.Fatalf("LookupIP err = %v, want ErrIPNotFound", err)
	}
	if _, err := r.LookupIPv4(context.Background(), "example.com"); !errors.Is(err, resolver.ErrIPNotFound) {
		t.Fatalf("LookupIPv4 err = %v, want ErrIPNotFound", err)
	}
	if _, err := r.LookupIPv6(context.Background(), "example.com"); !errors.Is(err, resolver.ErrIPNotFound) {
		t.Fatalf("LookupIPv6 err = %v, want ErrIPNotFound", err)
	}
	msg := new(mDNS.Msg)
	msg.SetQuestion("example.com.", mDNS.TypeHTTPS)
	if _, err := r.ExchangeContext(context.Background(), msg); !errors.Is(err, resolver.ErrIPNotFound) {
		t.Fatalf("ExchangeContext err = %v, want ErrIPNotFound", err)
	}
	if spy.calls.Load() != 0 {
		t.Fatalf("strict resolver leaked %d call(s) to fallback", spy.calls.Load())
	}
}

func TestStrictSingBoxResolverBlocksDirectDefaultOnMainInstanceButAllowsTestInstance(t *testing.T) {
	directTr := &stubDNSTransport{tag: "dns-direct"}
	tm := &stubDNSTransportManager{
		byTag: map[string]adapter.DNSTransport{"dns-direct": directTr},
		def:   directTr,
	}
	router := &stubDNSRouter{addrs: []netip.Addr{netip.MustParseAddr("198.51.100.10")}}
	spy := &spyFallbackResolver{}
	r := &singBoxResolver{
		fallback:   spy,
		transports: []string{"dns-remote"},
		strict:     true,
	}

	prev := activeDNSRouter.Swap(&dnsRouterHolder{
		router:           router,
		transportManager: tm,
		test:             false,
	})
	t.Cleanup(func() {
		activeDNSRouter.Store(prev)
	})

	if _, err := r.LookupIP(context.Background(), "target.example"); !errors.Is(err, resolver.ErrIPNotFound) {
		t.Fatalf("non-test strict LookupIP err = %v, want ErrIPNotFound", err)
	}
	if spy.calls.Load() != 0 {
		t.Fatalf("strict resolver leaked %d call(s) to fallback", spy.calls.Load())
	}

	// Temporary URLTest/SpeedTest instances legitimately use dns-direct without dns-remote.
	activeDNSRouter.Store(&dnsRouterHolder{
		router:           router,
		transportManager: tm,
		test:             true,
	})
	addrs, err := r.LookupIP(context.Background(), "target.example")
	if err != nil || len(addrs) != 1 {
		t.Fatalf("test instance LookupIP = (%v, %v), want 1 addr", addrs, err)
	}
	if router.lastTransportTag != "dns-direct" {
		t.Fatalf("test instance transport = %q, want dns-direct", router.lastTransportTag)
	}
}

func TestNewOutboundResolverBindsGroupDomainResolverAndFailsClosedOnMissingTag(t *testing.T) {
	groupTr := &stubDNSTransport{tag: "dns-group-7"}
	tm := &stubDNSTransportManager{
		byTag: map[string]adapter.DNSTransport{"dns-group-7": groupTr},
	}
	router := &stubDNSRouter{addrs: []netip.Addr{netip.MustParseAddr("203.0.113.7")}}

	ctx := service.ContextWithDefaultRegistry(context.Background())
	service.MustRegister[adapter.DNSRouter](ctx, router)
	service.MustRegister[adapter.DNSTransportManager](ctx, tm)

	var validOpts option.DialerOptions
	validOpts.DomainResolver = &option.DomainResolveOptions{Server: "dns-group-7"}
	outResolver, err := NewOutboundResolver(ctx, validOpts, nil)
	if err != nil || outResolver == nil {
		t.Fatalf("NewOutboundResolver err = %v, resolver = %v", err, outResolver)
	}
	addrs, err := outResolver.LookupIPv4(ctx, "entry.private.example")
	if err != nil || len(addrs) != 1 || addrs[0] != netip.MustParseAddr("203.0.113.7") {
		t.Fatalf("LookupIPv4 = (%v, %v)", addrs, err)
	}
	if router.lastTransportTag != "dns-group-7" {
		t.Fatalf("transport tag = %q, want dns-group-7", router.lastTransportTag)
	}

	var missingOpts option.DialerOptions
	missingOpts.DomainResolver = &option.DomainResolveOptions{Server: "dns-group-missing"}
	if _, err := NewOutboundResolver(ctx, missingOpts, nil); err == nil {
		t.Fatal("expected error for missing domain_resolver tag")
	}
}

func TestTestInstanceNeverPublishesDNSRouter(t *testing.T) {
	// A temporary box must not become the process-wide mihomo resolver.
	registryMu.Lock()
	registry = nil
	registryMu.Unlock()
	defer func() {
		registryMu.Lock()
		registry = nil
		registryMu.Unlock()
		refreshActiveLocked()
	}()

	router := &stubDNSRouter{addrs: []netip.Addr{netip.MustParseAddr("203.0.113.9")}}
	transports := &stubDNSTransportManager{byTag: map[string]adapter.DNSTransport{"dns-remote": &stubDNSTransport{tag: "dns-remote"}}}

	ctx := service.ContextWithDefaultRegistry(context.Background())
	service.MustRegister[adapter.DNSRouter](ctx, router)
	service.MustRegister[adapter.DNSTransportManager](ctx, transports)
	testCtx := ContextWithTestInstance(ctx)

	release := InstallProtectHook(testCtx)
	if activeDNSRouter.Load() != nil {
		t.Fatal("test instance published a DNS router")
	}
	release()

	mainRelease := InstallProtectHook(ctx)
	if activeDNSRouter.Load() == nil {
		t.Fatal("main instance did not publish its DNS router")
	}
	mainRelease()
	if activeDNSRouter.Load() != nil {
		t.Fatal("released main instance left a stale DNS router")
	}
}

func TestNewTargetResolverResolvesForTestInstanceWhenGlobalActiveDNSRouterIsNil(t *testing.T) {
	prev := activeDNSRouter.Swap(nil)
	t.Cleanup(func() {
		activeDNSRouter.Store(prev)
	})

	directTr := &stubDNSTransport{tag: "dns-direct"}
	remoteTr := &stubDNSTransport{tag: "dns-remote"}
	router := &stubDNSRouter{addrs: []netip.Addr{netip.MustParseAddr("198.51.100.42")}}

	// Test instance: only dns-direct exists and global activeDNSRouter is nil.
	testCtx := service.ContextWithDefaultRegistry(context.Background())
	service.MustRegister[adapter.DNSRouter](testCtx, router)
	service.MustRegister[adapter.DNSTransportManager](testCtx, &stubDNSTransportManager{
		byTag: map[string]adapter.DNSTransport{"dns-direct": directTr},
		def:   directTr,
	})
	testCtx = ContextWithTestInstance(testCtx)

	testTargetResolver := NewTargetResolver(testCtx)
	if testTargetResolver == nil {
		t.Fatal("expected non-nil instance target resolver for test context")
	}
	addrs, err := testTargetResolver.LookupIP(context.Background(), "cp.cloudflare.com")
	if err != nil || len(addrs) != 1 || addrs[0] != netip.MustParseAddr("198.51.100.42") {
		t.Fatalf("test instance target resolver LookupIP = (%v, %v)", addrs, err)
	}
	if router.lastTransportTag != "dns-direct" {
		t.Fatalf("test instance transport = %q, want dns-direct", router.lastTransportTag)
	}

	// Main instance without dns-remote must fail closed (never leak via dns-direct).
	mainNoRemoteCtx := service.ContextWithDefaultRegistry(context.Background())
	service.MustRegister[adapter.DNSRouter](mainNoRemoteCtx, router)
	service.MustRegister[adapter.DNSTransportManager](mainNoRemoteCtx, &stubDNSTransportManager{
		byTag: map[string]adapter.DNSTransport{"dns-direct": directTr},
		def:   directTr,
	})
	mainNoRemoteResolver := NewTargetResolver(mainNoRemoteCtx)
	if _, err := mainNoRemoteResolver.LookupIP(context.Background(), "target.example"); !errors.Is(err, resolver.ErrIPNotFound) {
		t.Fatalf("main instance without dns-remote err = %v, want ErrIPNotFound", err)
	}

	// Main instance with dns-remote must resolve via dns-remote.
	mainCtx := service.ContextWithDefaultRegistry(context.Background())
	service.MustRegister[adapter.DNSRouter](mainCtx, router)
	service.MustRegister[adapter.DNSTransportManager](mainCtx, &stubDNSTransportManager{
		byTag: map[string]adapter.DNSTransport{"dns-direct": directTr, "dns-remote": remoteTr},
		def:   remoteTr,
	})
	mainResolver := NewTargetResolver(mainCtx)
	addrs, err = mainResolver.LookupIP(context.Background(), "target.example")
	if err != nil || len(addrs) != 1 {
		t.Fatalf("main instance with dns-remote LookupIP = (%v, %v)", addrs, err)
	}
	if router.lastTransportTag != "dns-remote" {
		t.Fatalf("main instance transport = %q, want dns-remote", router.lastTransportTag)
	}

	// Test instance with BOTH dns-direct (even as Default()) and dns-remote must strictly use dns-remote.
	fullTestCtx := service.ContextWithDefaultRegistry(context.Background())
	service.MustRegister[adapter.DNSRouter](fullTestCtx, router)
	service.MustRegister[adapter.DNSTransportManager](fullTestCtx, &stubDNSTransportManager{
		byTag: map[string]adapter.DNSTransport{"dns-direct": directTr, "dns-remote": remoteTr},
		def:   directTr,
	})
	fullTestCtx = ContextWithTestInstance(fullTestCtx)
	fullTestResolver := NewTargetResolver(fullTestCtx)
	addrs, err = fullTestResolver.LookupIP(context.Background(), "cp.cloudflare.com")
	if err != nil || len(addrs) != 1 {
		t.Fatalf("full test instance LookupIP = (%v, %v)", addrs, err)
	}
	if router.lastTransportTag != "dns-remote" {
		t.Fatalf("full test instance transport = %q, want dns-remote", router.lastTransportTag)
	}
}

func TestInstallProtectHookOnTestInstanceInstallsNilFallbackSingBoxResolvers(t *testing.T) {
	resolverInstallMu.Lock()
	resolverInstalled = false
	resolverInstallMu.Unlock()

	testCtx := ContextWithTestInstance(service.ContextWithDefaultRegistry(context.Background()))
	release := InstallProtectHook(testCtx)
	defer release()

	for name, r := range map[string]resolver.Resolver{
		"DefaultResolver":         resolver.DefaultResolver,
		"ProxyServerHostResolver": resolver.ProxyServerHostResolver,
		"DirectHostResolver":      resolver.DirectHostResolver,
	} {
		sb, ok := r.(*singBoxResolver)
		if !ok {
			t.Fatalf("%s = %T, want *singBoxResolver", name, r)
		}
		if sb.fallback != nil {
			t.Fatalf("%s fallback = %T, want nil (cleartext SystemResolver must never be reachable)", name, sb.fallback)
		}
	}
}

func TestNewOutboundResolverDefaultsToDNSDirectWithoutResolveDialer(t *testing.T) {
	directTr := &stubDNSTransport{tag: "dns-direct"}
	remoteTr := &stubDNSTransport{tag: "dns-remote"}
	tm := &stubDNSTransportManager{
		byTag: map[string]adapter.DNSTransport{
			"dns-direct": directTr,
			"dns-remote": remoteTr,
		},
		def: remoteTr,
	}
	router := &stubDNSRouter{addrs: []netip.Addr{netip.MustParseAddr("198.51.100.55")}}

	ctx := service.ContextWithDefaultRegistry(context.Background())
	service.MustRegister[adapter.DNSRouter](ctx, router)
	service.MustRegister[adapter.DNSTransportManager](ctx, tm)

	// Simulate IP-literal server with ECH domain SNI (outboundDialer is not ResolveDialer, DomainResolver unset).
	var opts option.DialerOptions
	opts.DomainStrategy = option.DomainStrategy(boxConstant.DomainStrategyIPv4Only)
	outResolver, err := NewOutboundResolver(ctx, opts, nil)
	if err != nil || outResolver == nil {
		t.Fatalf("NewOutboundResolver = (%v, %v), want non-nil resolver", outResolver, err)
	}
	addrs, err := outResolver.LookupIP(ctx, "cloudflare-ech.com")
	if err != nil || len(addrs) != 1 || addrs[0] != netip.MustParseAddr("198.51.100.55") {
		t.Fatalf("LookupIP = (%v, %v)", addrs, err)
	}
	if router.lastTransportTag != "dns-direct" {
		t.Fatalf("transport tag = %q, want dns-direct", router.lastTransportTag)
	}
}

func TestMapDomainStrategy(t *testing.T) {
	cases := []struct {
		strategy boxConstant.DomainStrategy
		want     C.DNSPrefer
	}{
		{boxConstant.DomainStrategyAsIS, C.DualStack},
		{boxConstant.DomainStrategyPreferIPv4, C.IPv4Prefer},
		{boxConstant.DomainStrategyPreferIPv6, C.IPv6Prefer},
		{boxConstant.DomainStrategyIPv4Only, C.IPv4Only},
		{boxConstant.DomainStrategyIPv6Only, C.IPv6Only},
	}
	for _, tc := range cases {
		var legacyOpts option.DialerOptions
		legacyOpts.DomainStrategy = option.DomainStrategy(tc.strategy)
		if got := MapDomainStrategy(legacyOpts); got != tc.want {
			t.Fatalf("MapDomainStrategy(legacy=%v) = %v, want %v", tc.strategy, got, tc.want)
		}

		var resolverOpts option.DialerOptions
		resolverOpts.DomainResolver = &option.DomainResolveOptions{
			Strategy: option.DomainStrategy(tc.strategy),
		}
		if got := MapDomainStrategy(resolverOpts); got != tc.want {
			t.Fatalf("MapDomainStrategy(domain_resolver=%v) = %v, want %v", tc.strategy, got, tc.want)
		}
	}
}

func TestDefaultTransportRejectsFakeIPAndStrictLocalOnMainInstance(t *testing.T) {
	t.Run("rejects FakeIP even when named dns-remote or default", func(t *testing.T) {
		fakeIPTr := &stubDNSTransport{tag: "dns-remote", transportType: boxConstant.DNSTypeFakeIP}
		tm := &stubDNSTransportManager{
			byTag: map[string]adapter.DNSTransport{"dns-remote": fakeIPTr},
			def:   fakeIPTr,
		}
		r := &singBoxResolver{
			transports: []string{"dns-remote"},
			strict:     true,
		}
		if tr, ok := r.defaultTransport(&dnsRouterHolder{transportManager: tm, test: false}); ok || tr != nil {
			t.Fatalf("expected FakeIP transport rejected, got (%v, %v)", tr, ok)
		}
		nonStrict := &singBoxResolver{
			transports: []string{"dns-direct"},
			strict:     false,
		}
		if tr, ok := nonStrict.defaultTransport(&dnsRouterHolder{transportManager: tm, test: false}); ok || tr != nil {
			t.Fatalf("expected FakeIP default rejected even when non-strict, got (%v, %v)", tr, ok)
		}
	})

	t.Run("rejects local transport type when strict and not test", func(t *testing.T) {
		localTr := &stubDNSTransport{tag: "dns-remote", transportType: boxConstant.DNSTypeLocal}
		tm := &stubDNSTransportManager{
			byTag: map[string]adapter.DNSTransport{"dns-remote": localTr},
			def:   localTr,
		}
		r := &singBoxResolver{
			transports: []string{"dns-remote"},
			strict:     true,
		}
		if tr, ok := r.defaultTransport(&dnsRouterHolder{transportManager: tm, test: false}); ok || tr != nil {
			t.Fatalf("expected local transport rejected for strict main instance, got (%v, %v)", tr, ok)
		}
		// Allowed in test mode.
		if tr, ok := r.defaultTransport(&dnsRouterHolder{transportManager: tm, test: true}); !ok || tr != localTr {
			t.Fatalf("expected local transport allowed for test instance, got (%v, %v)", tr, ok)
		}
	})
}

func TestNewOutboundResolverRejectsFakeIPTransport(t *testing.T) {
	fakeIPTr := &stubDNSTransport{tag: "dns-fakeip", transportType: boxConstant.DNSTypeFakeIP}
	tm := &stubDNSTransportManager{
		byTag: map[string]adapter.DNSTransport{"dns-fakeip": fakeIPTr},
		def:   fakeIPTr,
	}
	router := &stubDNSRouter{addrs: []netip.Addr{netip.MustParseAddr("198.18.0.2")}}

	ctx := service.ContextWithDefaultRegistry(context.Background())
	service.MustRegister[adapter.DNSRouter](ctx, router)
	service.MustRegister[adapter.DNSTransportManager](ctx, tm)

	// Explicit fakeip domain_resolver must be rejected with error.
	var dialOpts option.DialerOptions
	dialOpts.DomainResolver = &option.DomainResolveOptions{Server: "dns-fakeip"}
	_, err := NewOutboundResolver(ctx, dialOpts, nil)
	if err == nil {
		t.Fatal("expected error when explicit DomainResolver points to FakeIP transport")
	}

	// Fallback default pointing only to FakeIP must not return a FakeIP resolver.
	outResolver, err := NewOutboundResolver(ctx, option.DialerOptions{}, nil)
	if err != nil {
		t.Fatalf("unexpected error on fallback without non-fakeip transport: %v", err)
	}
	if outResolver != nil {
		t.Fatalf("expected nil resolver when only FakeIP default exists, got %v", outResolver)
	}
}
