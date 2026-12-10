package dns

import (
	"context"
	"net/netip"
	"sync/atomic"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/service"

	mDNS "github.com/miekg/dns"
	"github.com/stretchr/testify/require"
)

type stubPlatformInterface struct {
	adapter.PlatformInterface
	clearDNSCacheCalls atomic.Int32
}

func (p *stubPlatformInterface) ClearDNSCache() {
	p.clearDNSCacheCalls.Add(1)
}

type envTrackingTransport struct {
	TransportAdapter
	env        []string
	resetCalls atomic.Int32
	queryCalls atomic.Int32
	answer     netip.Addr
}

func (t *envTrackingTransport) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	return nil
}

func (t *envTrackingTransport) Reset() {
	t.resetCalls.Add(1)
}

func (t *envTrackingTransport) Environment() []string {
	return t.env
}

func (t *envTrackingTransport) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	t.queryCalls.Add(1)
	if t.answer.IsValid() {
		return FixedResponse(message.Id, message.Question[0], []netip.Addr{t.answer}, 300), nil
	}
	return FixedResponseStatus(message, mDNS.RcodeSuccess), nil
}

func (t *envTrackingTransport) ExchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(*mDNS.Msg, error)) {
	callback(t.Exchange(ctx, message))
}

func TestRouterNewInitializesPlatformInterfaceAndClearCache(t *testing.T) {
	ctx := service.ContextWithDefaultRegistry(t.Context())
	platform := &stubPlatformInterface{}
	service.MustRegister[adapter.PlatformInterface](ctx, platform)

	router, err := NewRouter(ctx, log.NewNOPFactory(), option.DNSOptions{})
	require.NoError(t, err)
	require.Equal(t, platform, router.platformInterface)

	router.ClearCache()
	require.EqualValues(t, 1, platform.clearDNSCacheCalls.Load())
}

func TestRouterResetNetworkClearsDNSCacheAndResetsTransports(t *testing.T) {
	ctx := service.ContextWithDefaultRegistry(t.Context())
	registry := NewTransportRegistry()
	primary := &envTrackingTransport{
		TransportAdapter: NewTransportAdapter("fixture", "primary", nil),
		answer:           netip.MustParseAddr("192.0.2.55"),
	}
	RegisterTransport(registry, "fixture", func(_ context.Context, _ log.ContextLogger, _ string, _ struct{}) (adapter.DNSTransport, error) {
		return primary, nil
	})
	manager := NewTransportManager(registry, nil, "primary")
	service.MustRegister[adapter.DNSTransportManager](ctx, manager)
	require.NoError(t, manager.Create(ctx, log.NewNOPFactory().Logger(), "primary", "fixture", nil))

	scope := adapter.NewScope(ctx, log.NewNOPFactory().Logger())
	t.Cleanup(func() { require.NoError(t, scope.Close()) })
	require.NoError(t, manager.Initialize(nil))
	require.NoError(t, manager.Start(adapter.StartStateInitialize, scope))
	require.NoError(t, manager.Start(adapter.StartStateStart, scope))

	router, err := NewRouter(ctx, log.NewNOPFactory(), option.DNSOptions{})
	require.NoError(t, err)
	require.NoError(t, router.Start(adapter.StartStateStart, scope))

	addrs, err := router.Lookup(ctx, "cache-reset.example", adapter.DNSQueryOptions{Strategy: C.DomainStrategyIPv4Only})
	require.NoError(t, err)
	require.Equal(t, []netip.Addr{primary.answer}, addrs)
	require.EqualValues(t, 1, primary.queryCalls.Load())

	// Second lookup should hit cache.
	addrs, err = router.Lookup(ctx, "cache-reset.example", adapter.DNSQueryOptions{Strategy: C.DomainStrategyIPv4Only})
	require.NoError(t, err)
	require.Equal(t, []netip.Addr{primary.answer}, addrs)
	require.EqualValues(t, 1, primary.queryCalls.Load())

	// ResetNetwork must clear DNS client cache and reset transports.
	router.ResetNetwork()
	require.EqualValues(t, 1, primary.resetCalls.Load())

	addrs, err = router.Lookup(ctx, "cache-reset.example", adapter.DNSQueryOptions{Strategy: C.DomainStrategyIPv4Only})
	require.NoError(t, err)
	require.Equal(t, []netip.Addr{primary.answer}, addrs)
	require.EqualValues(t, 2, primary.queryCalls.Load())
}

func TestFallbackTransportEnvironmentAndResetPropagation(t *testing.T) {
	registry := NewTransportRegistry()
	first := &envTrackingTransport{
		TransportAdapter: NewTransportAdapter("fixture", "first", nil),
		env:              []string{"wifi-a", "192.168.1.1"},
		answer:           netip.MustParseAddr("192.0.2.10"),
	}
	second := &envTrackingTransport{
		TransportAdapter: NewTransportAdapter("fixture", "second", nil),
		env:              []string{"cell-b"},
		answer:           netip.MustParseAddr("192.0.2.11"),
	}
	RegisterTransport(registry, "fixture", func(_ context.Context, _ log.ContextLogger, tag string, _ struct{}) (adapter.DNSTransport, error) {
		switch tag {
		case "first":
			return first, nil
		case "second":
			return second, nil
		default:
			return nil, nil
		}
	})
	manager := NewTransportManager(registry, nil, "fb")
	ctx := service.ContextWith[adapter.DNSTransportManager](t.Context(), manager)
	logger := log.NewNOPFactory().Logger()

	require.NoError(t, manager.Create(ctx, logger, "first", "fixture", nil))
	require.NoError(t, manager.Create(ctx, logger, "second", "fixture", nil))
	require.NoError(t, manager.Create(ctx, logger, "fb", C.DNSTypeFallback, &option.FallbackDNSServerOptions{
		Servers: []string{"first", "second"},
	}))

	scope := adapter.NewScope(ctx, logger)
	t.Cleanup(func() { require.NoError(t, scope.Close()) })
	require.NoError(t, manager.Initialize(nil))
	require.NoError(t, manager.Start(adapter.StartStateInitialize, scope))
	require.NoError(t, manager.Start(adapter.StartStateStart, scope))

	fb, ok := manager.Transport("fb")
	require.True(t, ok)

	envTr, ok := fb.(adapter.DNSTransportWithEnvironment)
	require.True(t, ok)
	require.Equal(t, []string{"first", "wifi-a", "192.168.1.1", "second", "cell-b"}, envTr.Environment())

	fb.Reset()
	require.EqualValues(t, 1, first.resetCalls.Load())
	require.EqualValues(t, 1, second.resetCalls.Load())
}
