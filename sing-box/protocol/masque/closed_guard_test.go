package masque

import (
	"context"
	"errors"
	"github.com/sagernet/sing-box/protocol/mihomo_adapter"
	"net"
	"sync/atomic"
	"testing"

	C "github.com/metacubex/mihomo/constant"
	outboundAdapter "github.com/sagernet/sing-box/adapter/outbound"
	boxConstant "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

type spyConn struct {
	C.Conn
	closed atomic.Bool
}

func (c *spyConn) Close() error {
	c.closed.Store(true)
	return nil
}

type spyPacketConn struct {
	C.PacketConn
	closed atomic.Bool
}

func (c *spyPacketConn) Close() error {
	c.closed.Store(true)
	return nil
}

type racingProxyAdapter struct {
	C.ProxyAdapter
	dialHook   func()
	packetHook func()
	dialConn   *spyConn
	packetConn *spyPacketConn
	dialCalls  atomic.Int32
	closed     atomic.Bool
	closeCh    chan struct{}
}

func (p *racingProxyAdapter) DialContext(ctx context.Context, metadata *C.Metadata) (C.Conn, error) {
	p.dialCalls.Add(1)
	if p.dialHook != nil {
		p.dialHook()
	}
	return p.dialConn, nil
}

func (p *racingProxyAdapter) ListenPacketContext(ctx context.Context, metadata *C.Metadata) (C.PacketConn, error) {
	p.dialCalls.Add(1)
	if p.packetHook != nil {
		p.packetHook()
	}
	return p.packetConn, nil
}

func (p *racingProxyAdapter) Close() error {
	if p.closed.CompareAndSwap(false, true) && p.closeCh != nil {
		close(p.closeCh)
	}
	return nil
}

func newTestOutbound(proxy C.ProxyAdapter) *Outbound {
	return &Outbound{
		Adapter: outboundAdapter.NewAdapterWithDialerOptions(boxConstant.TypeMasque, "test-masque", []string{N.NetworkTCP, N.NetworkUDP}, option.DialerOptions{}),
		ctx:     context.Background(),
		pool:    mihomo_adapter.NewProxyPool(proxy, nil),
		logger:  log.NewNOPFactory().Logger(),
	}
}

func TestMasqueClosedGuardsBeforeAndAfterDial(t *testing.T) {
	dest := M.ParseSocksaddrHostPort("198.51.100.2", 443)

	t.Run("rejects TCP and UDP dials after Close without dialing proxy", func(t *testing.T) {
		proxy := &racingProxyAdapter{dialConn: &spyConn{}, packetConn: &spyPacketConn{}}
		out := newTestOutbound(proxy)
		_ = out.Close()

		if _, err := out.DialContext(context.Background(), N.NetworkTCP, dest); !errors.Is(err, net.ErrClosed) {
			t.Fatalf("DialContext TCP err = %v, want net.ErrClosed", err)
		}
		if _, err := out.ListenPacket(context.Background(), dest); !errors.Is(err, net.ErrClosed) {
			t.Fatalf("ListenPacket err = %v, want net.ErrClosed", err)
		}
		if proxy.dialCalls.Load() != 0 {
			t.Fatalf("expected 0 proxy dials after Close, got %d", proxy.dialCalls.Load())
		}
	})

	t.Run("closes leaked TCP conn when Close races during proxy.DialContext", func(t *testing.T) {
		conn := &spyConn{}
		var out *Outbound
		proxy := &racingProxyAdapter{
			dialConn: conn,
			dialHook: func() { _ = out.Close() },
		}
		out = newTestOutbound(proxy)

		got, err := out.DialContext(context.Background(), N.NetworkTCP, dest)
		if !errors.Is(err, net.ErrClosed) || got != nil {
			t.Fatalf("DialContext = (%v, %v), want (nil, net.ErrClosed)", got, err)
		}
		if !conn.closed.Load() {
			t.Fatal("expected leaked TCP conn to be closed after racing Close()")
		}
	})

	t.Run("closes leaked PacketConn when Close races during proxy.ListenPacketContext", func(t *testing.T) {
		pconn := &spyPacketConn{}
		var out *Outbound
		proxy := &racingProxyAdapter{
			packetConn: pconn,
			packetHook: func() { _ = out.Close() },
		}
		out = newTestOutbound(proxy)

		got, err := out.ListenPacket(context.Background(), dest)
		if !errors.Is(err, net.ErrClosed) || got != nil {
			t.Fatalf("ListenPacket = (%v, %v), want (nil, net.ErrClosed)", got, err)
		}
		if !pconn.closed.Load() {
			t.Fatal("expected leaked PacketConn to be closed after racing Close()")
		}
	})
}

func TestMasqueStreamTrackingPreservesActiveStreamsAndRetiresWhenUnreferenced(t *testing.T) {
	dest := M.ParseSocksaddrHostPort("198.51.100.2", 443)

	gen1 := &racingProxyAdapter{
		dialConn:   &spyConn{},
		packetConn: &spyPacketConn{},
		closeCh:    make(chan struct{}),
	}
	gen2 := &racingProxyAdapter{
		dialConn:   &spyConn{},
		packetConn: &spyPacketConn{},
		closeCh:    make(chan struct{}),
	}
	var created atomic.Int32
	out := &Outbound{
		Adapter: outboundAdapter.NewAdapterWithDialerOptions(boxConstant.TypeMasque, "test-masque", []string{N.NetworkTCP, N.NetworkUDP}, option.DialerOptions{}),
		ctx:     context.Background(),
		pool: mihomo_adapter.NewProxyPool(gen1, func() (C.ProxyAdapter, error) {
			created.Add(1)
			return gen2, nil
		}),
		logger: log.NewNOPFactory().Logger(),
	}
	defer out.Close()

	// (a) Active TCP + UDP streams must keep gen1 open across CloseIdleConnections() / SetKeepIdleConnections(false).
	tcpConn, err := out.DialContext(context.Background(), N.NetworkTCP, dest)
	if err != nil {
		t.Fatalf("DialContext TCP: %v", err)
	}
	if up, ok := tcpConn.(interface{ Upstream() any }); !ok || up.Upstream() == nil {
		t.Fatalf("expected TCP wrapper to expose Upstream(), got %T", tcpConn)
	}
	udpConn, err := out.ListenPacket(context.Background(), dest)
	if err != nil {
		t.Fatalf("ListenPacket: %v", err)
	}
	if up, ok := udpConn.(interface{ Upstream() any }); !ok || up.Upstream() == nil {
		t.Fatalf("expected UDP wrapper to expose Upstream(), got %T", udpConn)
	}

	out.CloseIdleConnections()
	out.SetKeepIdleConnections(false)

	if gen1.closed.Load() {
		t.Fatal("gen1 proxy closed while active TCP and UDP streams were still open")
	}

	// Closing only TCP stream leaves UDP stream active, so gen1 must still remain open (and duplicate Close is idempotent).
	_ = tcpConn.Close()
	_ = tcpConn.Close()
	if gen1.closed.Load() {
		t.Fatal("gen1 proxy closed while active UDP stream was still open")
	}

	// Closing the last active stream retires and closes gen1.
	_ = udpConn.Close()
	select {
	case <-gen1.closeCh:
	default:
		// closeAsyncLocked runs in a goroutine; wait briefly on closeCh.
		<-gen1.closeCh
	}

	// (b) Dialing while SetKeepIdleConnections(false) creates gen2 and closes gen2 as soon as the stream closes.
	probeConn, err := out.DialContext(context.Background(), N.NetworkTCP, dest)
	if err != nil {
		t.Fatalf("probe DialContext: %v", err)
	}
	if created.Load() != 1 {
		t.Fatalf("expected 1 new generation created, got %d", created.Load())
	}
	if gen2.closed.Load() {
		t.Fatal("gen2 proxy closed while probe stream was still open")
	}
	_ = probeConn.Close()
	<-gen2.closeCh
}
