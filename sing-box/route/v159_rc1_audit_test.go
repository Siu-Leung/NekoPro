package route

import (
	"context"
	"errors"
	"io"
	"net"
	"net/netip"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/trafficcontrol"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/group"
	"github.com/sagernet/sing/common/buf"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

type blockingDialOutbound struct {
	outbound.Adapter
	dialStarted chan struct{}
	dialCtxErr  atomic.Value
}

func (o *blockingDialOutbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	select {
	case <-o.dialStarted:
	default:
		close(o.dialStarted)
	}
	<-ctx.Done()
	o.dialCtxErr.Store(ctx.Err())
	return nil, ctx.Err()
}

func (o *blockingDialOutbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, net.ErrClosed
}

type routeTestOutboundMgr struct {
	adapter.OutboundManager
	byTag map[string]adapter.Outbound
}

func (m *routeTestOutboundMgr) Outbound(tag string) (adapter.Outbound, bool) {
	ob, ok := m.byTag[tag]
	return ob, ok
}

func TestV159SelectorSwitchCancelsRouterDispatchedInFlightDial(t *testing.T) {
	ctx := service.ContextWithDefaultRegistry(context.Background())

	nodeA := &blockingDialOutbound{
		Adapter:     outbound.NewAdapter(C.TypeSOCKS, "node-a", []string{N.NetworkTCP}, nil),
		dialStarted: make(chan struct{}),
	}
	nodeB := &blockingDialOutbound{
		Adapter:     outbound.NewAdapter(C.TypeSOCKS, "node-b", []string{N.NetworkTCP}, nil),
		dialStarted: make(chan struct{}),
	}
	obMgr := &routeTestOutboundMgr{
		byTag: map[string]adapter.Outbound{"node-a": nodeA, "node-b": nodeB},
	}
	service.MustRegister[adapter.OutboundManager](ctx, obMgr)

	selAdapter, err := group.NewSelector(ctx, nil, log.NewNOPFactory().Logger(), "proxy", option.SelectorOutboundOptions{
		Outbounds:                 []string{"node-a", "node-b"},
		Default:                   "node-a",
		InterruptExistConnections: true,
	})
	if err != nil {
		t.Fatalf("NewSelector: %v", err)
	}
	sel := selAdapter.(*group.Selector)
	if err := sel.Start(adapter.StartStateStart, nil); err != nil {
		t.Fatalf("Start: %v", err)
	}

	// Exercise Router.routeConnection's exact registerInterrupt + interruptCloser path.
	dialCtx, cancelDial := context.WithCancel(context.Background())
	defer cancelDial()
	inboundConn, peerConn := net.Pipe()
	defer inboundConn.Close()
	defer peerConn.Close()

	chain := []adapter.Outbound{sel, nodeA}
	_, err = registerInterrupt(chain, interruptCloser{closer: inboundConn, cancel: cancelDial}, nil)
	if err != nil {
		t.Fatalf("registerInterrupt: %v", err)
	}

	dialDone := make(chan error, 1)
	go func() {
		_, err := nodeA.DialContext(dialCtx, N.NetworkTCP, M.ParseSocksaddr("93.184.216.34:443"))
		dialDone <- err
	}()

	select {
	case <-nodeA.dialStarted:
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for nodeA dial to start")
	}

	// Switching Selector from node-a to node-b must immediately cancel nodeA's dialCtx.
	if !sel.SelectOutbound("node-b") {
		t.Fatal("SelectOutbound(node-b) returned false")
	}

	select {
	case err := <-dialDone:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("expected context.Canceled from cancelled in-flight dial, got %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Selector switch did not cancel Router-dispatched in-flight dial")
	}
}

type staleSwitchGroupOutbound struct {
	outbound.Adapter
	leaf adapter.Outbound
}

func (g *staleSwitchGroupOutbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	return nil, net.ErrClosed
}

func (g *staleSwitchGroupOutbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, net.ErrClosed
}

func (g *staleSwitchGroupOutbound) Now() string { return g.leaf.Tag() }

func (g *staleSwitchGroupOutbound) All() []string { return []string{g.leaf.Tag()} }

func (g *staleSwitchGroupOutbound) Selected(network string) adapter.Outbound { return g.leaf }

func (g *staleSwitchGroupOutbound) AttachConnection(closer io.Closer) func() {
	return func() {}
}

func (g *staleSwitchGroupOutbound) AttachSelectedConnection(selected adapter.Outbound, closer io.Closer) (func(), bool) {
	// Simulate concurrent Selector switch between resolveOutbound() and registerInterrupt().
	return nil, false
}

type dummyPacketConn struct {
	closed atomic.Int32
}

func (p *dummyPacketConn) ReadPacket(buffer *buf.Buffer) (M.Socksaddr, error) {
	return M.Socksaddr{}, net.ErrClosed
}

func (p *dummyPacketConn) WritePacket(buffer *buf.Buffer, destination M.Socksaddr) error {
	return net.ErrClosed
}

func (p *dummyPacketConn) Close() error {
	p.closed.Add(1)
	return nil
}

func (p *dummyPacketConn) LocalAddr() net.Addr                { return &net.UDPAddr{} }
func (p *dummyPacketConn) SetDeadline(t time.Time) error      { return nil }
func (p *dummyPacketConn) SetReadDeadline(t time.Time) error  { return nil }
func (p *dummyPacketConn) SetWriteDeadline(t time.Time) error { return nil }

func TestRouteConnectionAndPacketRegisterInterruptFailureNoTrackerLeak(t *testing.T) {
	ctx := service.ContextWithDefaultRegistry(context.Background())

	leaf := &blockingDialOutbound{
		Adapter:     outbound.NewAdapter(C.TypeSOCKS, "leaf", []string{N.NetworkTCP, N.NetworkUDP}, nil),
		dialStarted: make(chan struct{}),
	}
	staleGroup := &staleSwitchGroupOutbound{
		Adapter: outbound.NewAdapter(C.TypeSelector, "proxy", []string{N.NetworkTCP, N.NetworkUDP}, nil),
		leaf:    leaf,
	}
	obMgr := &routeTestOutboundMgr{
		byTag: map[string]adapter.Outbound{"proxy": staleGroup, "leaf": leaf},
	}

	tm := trafficcontrol.NewManager()
	router := &Router{
		ctx:          ctx,
		logger:       log.NewNOPFactory().Logger(),
		outbound:     &defaultRouteTestOutboundMgr{routeTestOutboundMgr: obMgr, def: staleGroup},
		dns:          nopRouteTestDNSRouter{},
		dnsTransport: nopRouteTestDNSTransportMgr{},
	}
	router.AppendTracker(tm)

	// (a) TCP RouteConnectionEx: registerInterrupt returns net.ErrClosed -> zero leaked connections in trafficcontrol.Manager.
	c1, c2 := net.Pipe()
	defer c2.Close()
	var tcpOnCloseCalls atomic.Int32
	var tcpCloseErr error
	router.RouteConnectionEx(ctx, c1, adapter.InboundContext{
		Destination: M.ParseSocksaddrHostPort("93.184.216.34", 443),
	}, func(err error) {
		tcpOnCloseCalls.Add(1)
		tcpCloseErr = err
	})
	if tcpOnCloseCalls.Load() != 1 || !errors.Is(tcpCloseErr, net.ErrClosed) {
		t.Fatalf("TCP onClose calls=%d err=%v, want (1, net.ErrClosed)", tcpOnCloseCalls.Load(), tcpCloseErr)
	}
	if got := tm.ConnectionsLen(); got != 0 {
		t.Fatalf("TCP leaked %d active connection(s) in trafficcontrol.Manager", got)
	}

	// (b) UDP RoutePacketConnectionEx (including FakeIP wrapper): registerInterrupt returns net.ErrClosed -> zero leaked connections.
	pConn := &dummyPacketConn{}
	var udpOnCloseCalls atomic.Int32
	var udpCloseErr error
	router.RoutePacketConnectionEx(ctx, pConn, adapter.InboundContext{
		FakeIP:            true,
		OriginDestination: M.ParseSocksaddrHostPort("198.18.0.5", 53),
		Destination:       M.ParseSocksaddrHostPort("93.184.216.34", 53),
	}, func(err error) {
		udpOnCloseCalls.Add(1)
		udpCloseErr = err
	})
	if udpOnCloseCalls.Load() != 1 || !errors.Is(udpCloseErr, net.ErrClosed) {
		t.Fatalf("UDP onClose calls=%d err=%v, want (1, net.ErrClosed)", udpOnCloseCalls.Load(), udpCloseErr)
	}
	if pConn.closed.Load() == 0 {
		t.Fatal("expected underlying UDP PacketConn to be closed on registerInterrupt failure")
	}
	if got := tm.ConnectionsLen(); got != 0 {
		t.Fatalf("UDP leaked %d active connection(s) in trafficcontrol.Manager", got)
	}
}

type defaultRouteTestOutboundMgr struct {
	*routeTestOutboundMgr
	def adapter.Outbound
}

func (m *defaultRouteTestOutboundMgr) Default() adapter.Outbound { return m.def }

type nopRouteTestDNSRouter struct {
	adapter.DNSRouter
}

func (nopRouteTestDNSRouter) LookupReverseMapping(ip netip.Addr) (string, bool) { return "", false }

type nopRouteTestDNSTransportMgr struct {
	adapter.DNSTransportManager
}

func (nopRouteTestDNSTransportMgr) FakeIP() adapter.FakeIPTransport { return nil }
