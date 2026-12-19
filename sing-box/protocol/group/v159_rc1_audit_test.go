package group

import (
	"context"
	"net"
	"sync/atomic"
	"testing"
	"time"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/urltest"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

type stubGroupOutbound struct {
	outbound.Adapter
}

func newStubGroupOutbound(tag string) *stubGroupOutbound {
	return &stubGroupOutbound{
		Adapter: outbound.NewAdapter(C.TypeSOCKS, tag, []string{N.NetworkTCP, N.NetworkUDP}, nil),
	}
}

func (o *stubGroupOutbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	return nil, net.ErrClosed
}

func (o *stubGroupOutbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, net.ErrClosed
}

type stubGroupOutboundManager struct {
	adapter.OutboundManager
	byTag map[string]adapter.Outbound
}

func (m *stubGroupOutboundManager) Outbound(tag string) (adapter.Outbound, bool) {
	ob, ok := m.byTag[tag]
	return ob, ok
}

type stubDetourDNSTransport struct {
	adapter.DNSTransport
	tag        string
	references []string
	resetCount atomic.Int32
}

func (t *stubDetourDNSTransport) Tag() string                                                 { return t.tag }
func (t *stubDetourDNSTransport) Type() string                                                { return C.DNSTypeHTTPS }
func (t *stubDetourDNSTransport) References() ([]string, []string)                            { return t.references, nil }
func (t *stubDetourDNSTransport) Reset()                                                      { t.resetCount.Add(1) }
func (t *stubDetourDNSTransport) Exchange(ctx context.Context, msg *mDNS.Msg) (*mDNS.Msg, error) { return nil, nil }

type stubGroupDNSTransportManager struct {
	adapter.DNSTransportManager
	transports []adapter.DNSTransport
}

func (m *stubGroupDNSTransportManager) Transports() []adapter.DNSTransport {
	return m.transports
}

type stubGroupDNSRouter struct {
	adapter.DNSRouter
	clearCount atomic.Int32
}

func (r *stubGroupDNSRouter) ClearCache() {
	r.clearCount.Add(1)
}

func TestV159SelectorSwitchResetsDetourDNSTransportAndClearsCache(t *testing.T) {
	ctx := service.ContextWithDefaultRegistry(context.Background())
	nodeA := newStubGroupOutbound("node-a")
	nodeB := newStubGroupOutbound("node-b")
	obMgr := &stubGroupOutboundManager{
		byTag: map[string]adapter.Outbound{"node-a": nodeA, "node-b": nodeB},
	}
	service.MustRegister[adapter.OutboundManager](ctx, obMgr)

	detourTr := &stubDetourDNSTransport{tag: "dns-remote", references: []string{"proxy"}}
	directTr := &stubDetourDNSTransport{tag: "dns-direct", references: nil}
	service.MustRegister[adapter.DNSTransportManager](ctx, &stubGroupDNSTransportManager{
		transports: []adapter.DNSTransport{detourTr, directTr},
	})
	dnsRouter := &stubGroupDNSRouter{}
	service.MustRegister[adapter.DNSRouter](ctx, dnsRouter)

	selAdapter, err := NewSelector(ctx, nil, log.NewNOPFactory().Logger(), "proxy", option.SelectorOutboundOptions{
		Outbounds:                 []string{"node-a", "node-b"},
		Default:                   "node-a",
		InterruptExistConnections: true,
	})
	if err != nil {
		t.Fatalf("NewSelector: %v", err)
	}
	sel := selAdapter.(*Selector)
	if err := sel.Start(adapter.StartStateStart, nil); err != nil {
		t.Fatalf("Start: %v", err)
	}

	if !sel.SelectOutbound("node-b") {
		t.Fatal("SelectOutbound(node-b) returned false")
	}
	if detourTr.resetCount.Load() != 1 {
		t.Fatalf("expected detour DNS transport reset once, got %d", detourTr.resetCount.Load())
	}
	if directTr.resetCount.Load() != 0 {
		t.Fatalf("expected direct DNS transport untouched, got %d", directTr.resetCount.Load())
	}
	if dnsRouter.clearCount.Load() != 1 {
		t.Fatalf("expected dnsRouter.ClearCache called once, got %d", dnsRouter.clearCount.Load())
	}
}

func TestV159URLTestToleranceUint16OverflowAvoided(t *testing.T) {
	ctx := service.ContextWithDefaultRegistry(context.Background())
	history := urltest.NewHistoryStorage()
	service.MustRegisterPtr(ctx, history)

	slow := newStubGroupOutbound("slow")
	fast := newStubGroupOutbound("fast")
	obMgr := &stubGroupOutboundManager{
		byTag: map[string]adapter.Outbound{"slow": slow, "fast": fast},
	}
	service.MustRegister[adapter.OutboundManager](ctx, obMgr)

	// 65500 + 50 overflows uint16 to 14 if computed in uint16!
	history.StoreURLTestHistory("slow", &adapter.URLTestHistory{Time: time.Now(), Delay: 65500})
	history.StoreURLTestHistory("fast", &adapter.URLTestHistory{Time: time.Now(), Delay: 50})

	group, err := NewURLTestGroup(
		ctx,
		obMgr,
		log.NewNOPFactory().Logger(),
		[]adapter.Outbound{slow, fast},
		"https://cp.cloudflare.com/generate_204",
		time.Hour,
		50,
		time.Hour,
		true,
	)
	if err != nil {
		t.Fatalf("NewURLTestGroup: %v", err)
	}
	group.selectedOutboundTCP.Store(slow)
	best, ok := group.Select(N.NetworkTCP)
	if !ok || best == nil {
		t.Fatal("expected Select to return an outbound")
	}
	if best.Tag() != "fast" {
		t.Fatalf("expected fast (50ms) to beat slow (65500ms) without uint16 overflow, got %q", best.Tag())
	}
}
