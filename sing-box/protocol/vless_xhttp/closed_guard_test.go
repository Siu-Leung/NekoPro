package vless_xhttp

import (
	"context"
	"errors"
	"github.com/sagernet/sing-box/protocol/mihomo_adapter"
	"net"
	"sync/atomic"
	"testing"
	"time"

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

func (p *racingProxyAdapter) Close() error { return nil }

func newTestOutbound(proxy C.ProxyAdapter) *Outbound {
	return &Outbound{
		Adapter: outboundAdapter.NewAdapterWithDialerOptions(boxConstant.TypeVlessXHTTP, "test-xhttp", []string{N.NetworkTCP, N.NetworkUDP}, option.DialerOptions{}),
		ctx:     context.Background(),
		pool:    mihomo_adapter.NewProxyPool(proxy, nil),
		logger:  log.NewNOPFactory().Logger(),
	}
}

func TestVlessXHTTPClosedGuardsBeforeAndAfterDial(t *testing.T) {
	dest := M.ParseSocksaddrHostPort("198.51.100.1", 443)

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

	_ = time.Second
}
