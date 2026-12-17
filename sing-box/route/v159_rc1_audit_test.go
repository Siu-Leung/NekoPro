package route

import (
	"context"
	"errors"
	"net"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/group"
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
