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
	"github.com/sagernet/sing/common/uot"
)

type pipeMihomoConn struct {
	C.Conn
	raw net.Conn
}

func (p *pipeMihomoConn) Read(b []byte) (int, error)         { return p.raw.Read(b) }
func (p *pipeMihomoConn) Write(b []byte) (int, error)        { return p.raw.Write(b) }
func (p *pipeMihomoConn) Close() error                       { return p.raw.Close() }
func (p *pipeMihomoConn) LocalAddr() net.Addr                { return p.raw.LocalAddr() }
func (p *pipeMihomoConn) RemoteAddr() net.Addr               { return p.raw.RemoteAddr() }
func (p *pipeMihomoConn) SetDeadline(t time.Time) error      { return p.raw.SetDeadline(t) }
func (p *pipeMihomoConn) SetReadDeadline(t time.Time) error  { return p.raw.SetReadDeadline(t) }
func (p *pipeMihomoConn) SetWriteDeadline(t time.Time) error { return p.raw.SetWriteDeadline(t) }

type spyCloseConn struct {
	C.Conn
	closed atomic.Bool
}

func (c *spyCloseConn) Close() error {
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
	dialFn     func() (C.Conn, error)
	dialConn   C.Conn
	packetConn C.PacketConn
	packetErr  error
	dialCalls  atomic.Int32
	closed     atomic.Bool
	closeCh    chan struct{}
}

func (p *racingProxyAdapter) DialContext(ctx context.Context, metadata *C.Metadata) (C.Conn, error) {
	p.dialCalls.Add(1)
	if p.dialHook != nil {
		p.dialHook()
	}
	if p.dialFn != nil {
		return p.dialFn()
	}
	return p.dialConn, nil
}

func (p *racingProxyAdapter) ListenPacketContext(ctx context.Context, metadata *C.Metadata) (C.PacketConn, error) {
	p.dialCalls.Add(1)
	if p.packetHook != nil {
		p.packetHook()
	}
	return p.packetConn, p.packetErr
}

func (p *racingProxyAdapter) Close() error {
	if p.closed.CompareAndSwap(false, true) && p.closeCh != nil {
		close(p.closeCh)
	}
	return nil
}

func newTestOutbound(proxy C.ProxyAdapter) *Outbound {
	out := &Outbound{
		Adapter: outboundAdapter.NewAdapterWithDialerOptions(boxConstant.TypeVlessXHTTP, "test-xhttp", []string{N.NetworkTCP, N.NetworkUDP}, option.DialerOptions{}),
		ctx:     context.Background(),
		pool:    mihomo_adapter.NewProxyPool(proxy, nil),
		logger:  log.NewNOPFactory().Logger(),
	}
	out.uotClient = &uot.Client{
		Dialer:  (vlessXHTTPDialer)(out.createProxy),
		Version: uot.Version,
	}
	return out
}

func TestVlessXHTTPClosedGuardsBeforeAndAfterDial(t *testing.T) {
	dest := M.ParseSocksaddrHostPort("198.51.100.1", 443)

	t.Run("rejects TCP and UDP dials after Close without dialing proxy", func(t *testing.T) {
		proxy := &racingProxyAdapter{dialConn: &spyCloseConn{}, packetConn: &spyPacketConn{}}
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
		conn := &spyCloseConn{}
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

func TestVlessXHTTPStreamTrackingAndUoTFallback(t *testing.T) {
	dest := M.ParseSocksaddrHostPort("198.51.100.1", 53)

	t.Run("active TCP and native UDP streams delay idle retirement until closed", func(t *testing.T) {
		gen1 := &racingProxyAdapter{
			dialConn:   &spyCloseConn{},
			packetConn: &spyPacketConn{},
			closeCh:    make(chan struct{}),
		}
		gen2 := &racingProxyAdapter{
			dialConn:   &spyCloseConn{},
			packetConn: &spyPacketConn{},
			closeCh:    make(chan struct{}),
		}
		out := &Outbound{
			Adapter: outboundAdapter.NewAdapterWithDialerOptions(boxConstant.TypeVlessXHTTP, "test-xhttp", []string{N.NetworkTCP, N.NetworkUDP}, option.DialerOptions{}),
			ctx:     context.Background(),
			pool: mihomo_adapter.NewProxyPool(gen1, func() (C.ProxyAdapter, error) {
				return gen2, nil
			}),
			logger: log.NewNOPFactory().Logger(),
		}
		out.uotClient = &uot.Client{
			Dialer:  (vlessXHTTPDialer)(out.createProxy),
			Version: uot.Version,
		}
		defer out.Close()

		tcpConn, err := out.DialContext(context.Background(), N.NetworkTCP, dest)
		if err != nil {
			t.Fatalf("DialContext TCP: %v", err)
		}
		if up, ok := tcpConn.(interface{ Upstream() any }); !ok || up.Upstream() == nil {
			t.Fatalf("expected TCP wrapper Upstream(), got %T", tcpConn)
		}
		udpConn, err := out.ListenPacket(context.Background(), dest)
		if err != nil {
			t.Fatalf("ListenPacket native UDP: %v", err)
		}
		if up, ok := udpConn.(interface{ Upstream() any }); !ok || up.Upstream() == nil {
			t.Fatalf("expected UDP wrapper Upstream(), got %T", udpConn)
		}

		out.CloseIdleConnections()
		out.SetKeepIdleConnections(false)
		if gen1.closed.Load() {
			t.Fatal("gen1 closed while active TCP and native UDP streams were open")
		}

		_ = tcpConn.Close()
		if gen1.closed.Load() {
			t.Fatal("gen1 closed while native UDP stream was still open")
		}
		_ = udpConn.Close()

		select {
		case <-gen1.closeCh:
		case <-time.After(2 * time.Second):
			t.Fatal("gen1 did not close after last active stream closed")
		}

		// Dialing while SetKeepIdleConnections(false) creates gen2 and closes it when stream closes.
		probeConn, err := out.DialContext(context.Background(), N.NetworkTCP, dest)
		if err != nil {
			t.Fatalf("probe DialContext: %v", err)
		}
		if gen2.closed.Load() {
			t.Fatal("gen2 closed while probe stream was still open")
		}
		_ = probeConn.Close()
		select {
		case <-gen2.closeCh:
		case <-time.After(2 * time.Second):
			t.Fatal("gen2 did not close after probe stream closed under SetKeepIdleConnections(false)")
		}
	})

	t.Run("UoT fallback tracks single stream without double-tracking or leaking stream count", func(t *testing.T) {
		for _, nativeErr := range []error{errors.New("native udp unsupported"), nil} {
			var serverPipes []net.Conn
			defer func() {
				for _, p := range serverPipes {
					_ = p.Close()
				}
			}()
			gen := &racingProxyAdapter{
				packetConn: nil,
				packetErr:  nativeErr,
				closeCh:    make(chan struct{}),
				dialFn: func() (C.Conn, error) {
					c1, c2 := net.Pipe()
					serverPipes = append(serverPipes, c2)
					// Drain UoT request header asynchronously so Write/handshake never blocks.
					go func() {
						buf := make([]byte, 256)
						for {
							if _, rErr := c2.Read(buf); rErr != nil {
								return
							}
						}
					}()
					return &pipeMihomoConn{raw: c1}, nil
				},
			}
			out := newTestOutbound(gen)
			defer out.Close()

			uotPC, err := out.ListenPacket(context.Background(), dest)
			if err != nil {
				t.Fatalf("ListenPacket UoT fallback (nativeErr=%v): %v", nativeErr, err)
			}

			// Trigger UoT lazy stream dial if not yet connected by writing one UDP packet.
			if _, err := uotPC.WriteTo([]byte("ping"), dest.UDPAddr()); err != nil {
				_ = uotPC.Close()
				t.Fatalf("uotPC.WriteTo: %v", err)
			}

			out.SetKeepIdleConnections(false)
			if gen.closed.Load() {
				t.Fatalf("gen closed while UoT stream was still active (nativeErr=%v)", nativeErr)
			}

			_ = uotPC.Close()
			select {
			case <-gen.closeCh:
			case <-time.After(2 * time.Second):
				t.Fatalf("gen did not close after UoT stream closed (stream count leaked! nativeErr=%v)", nativeErr)
			}
		}
	})
}
