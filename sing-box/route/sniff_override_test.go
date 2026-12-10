package route

import (
	"context"
	"io"
	"net"
	"net/netip"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing/common/buf"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
)

func TestOverrideSniffDestinationPreservesRouteOriginalAndClearsAddresses(t *testing.T) {
	origIP := M.ParseSocksaddrHostPort("198.51.100.7", 443)
	metadata := &adapter.InboundContext{
		Destination:          origIP,
		Domain:               "api.example.com",
		DestinationAddresses: []netip.Addr{netip.MustParseAddr("198.51.100.7")},
	}

	overrideSniffDestination(metadata)

	if metadata.RouteOriginalDestination != origIP {
		t.Fatalf("RouteOriginalDestination = %v, want %v", metadata.RouteOriginalDestination, origIP)
	}
	wantDest := M.Socksaddr{Fqdn: "api.example.com", Port: 443}
	if metadata.Destination != wantDest {
		t.Fatalf("Destination = %v, want %v", metadata.Destination, wantDest)
	}
	if metadata.DestinationAddresses != nil {
		t.Fatalf("DestinationAddresses = %v, want nil", metadata.DestinationAddresses)
	}

	// A second sniff override must NOT clobber the already-recorded original destination.
	metadata.Domain = "sub.example.com"
	metadata.DestinationAddresses = []netip.Addr{netip.MustParseAddr("203.0.113.9")}
	overrideSniffDestination(metadata)

	if metadata.RouteOriginalDestination != origIP {
		t.Fatalf("second override clobbered RouteOriginalDestination = %v, want %v", metadata.RouteOriginalDestination, origIP)
	}
	if metadata.Destination != (M.Socksaddr{Fqdn: "sub.example.com", Port: 443}) {
		t.Fatalf("Destination = %v, want sub.example.com:443", metadata.Destination)
	}
	if metadata.DestinationAddresses != nil {
		t.Fatalf("DestinationAddresses = %v, want nil", metadata.DestinationAddresses)
	}
}

type closeTrackingPacketConn struct {
	closed atomic.Bool
}

func (c *closeTrackingPacketConn) ReadPacket(buffer *buf.Buffer) (M.Socksaddr, error) {
	return M.Socksaddr{}, net.ErrClosed
}

func (c *closeTrackingPacketConn) WritePacket(buffer *buf.Buffer, destination M.Socksaddr) error {
	return net.ErrClosed
}

func (c *closeTrackingPacketConn) Close() error {
	c.closed.Store(true)
	return nil
}

func (c *closeTrackingPacketConn) LocalAddr() net.Addr                { return &net.UDPAddr{} }
func (c *closeTrackingPacketConn) SetDeadline(t time.Time) error      { return nil }
func (c *closeTrackingPacketConn) SetReadDeadline(t time.Time) error  { return nil }
func (c *closeTrackingPacketConn) SetWriteDeadline(t time.Time) error { return nil }

func TestConnectionManagerClosedNotifiesOnCloseWithErrClosed(t *testing.T) {
	mgr := &ConnectionManager{logger: logger.NOP()}
	mgr.closed.Store(true)

	t.Run("TCP", func(t *testing.T) {
		conn := &panicBehaviorConn{}
		var (
			called atomic.Int32
			gotErr error
		)
		mgr.NewConnection(context.Background(), nil, conn, adapter.InboundContext{}, func(err error) {
			called.Add(1)
			gotErr = err
		})
		if conn.closeCalls.Load() == 0 {
			t.Fatal("expected TCP conn to be closed")
		}
		if called.Load() != 1 || gotErr != net.ErrClosed {
			t.Fatalf("onClose calls=%d err=%v, want 1 and net.ErrClosed", called.Load(), gotErr)
		}
	})

	t.Run("UDP", func(t *testing.T) {
		pconn := &closeTrackingPacketConn{}
		var (
			called atomic.Int32
			gotErr error
		)
		mgr.NewPacketConnection(context.Background(), nil, pconn, adapter.InboundContext{}, func(err error) {
			called.Add(1)
			gotErr = err
		})
		if !pconn.closed.Load() {
			t.Fatal("expected PacketConn to be closed")
		}
		if called.Load() != 1 || gotErr != net.ErrClosed {
			t.Fatalf("onClose calls=%d err=%v, want 1 and net.ErrClosed", called.Load(), gotErr)
		}
	})
}

type handshakeWritePanicConn struct {
	panicBehaviorConn
	readEOFOnce bool
}

func (c *handshakeWritePanicConn) NeedHandshakeForWrite() bool { return true }

func (c *handshakeWritePanicConn) Read(b []byte) (int, error) {
	return 0, io.EOF
}

type stubDialer struct {
	remote net.Conn
}

func (d stubDialer) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	return d.remote, nil
}

func (d stubDialer) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, net.ErrClosed
}

func TestConnectionManagerSourceEOFGoroutineRecoversPanic(t *testing.T) {
	mgr := &ConnectionManager{logger: logger.NOP()}
	src := &panicBehaviorConn{}
	remote := &handshakeWritePanicConn{
		panicBehaviorConn: panicBehaviorConn{
			panicAfterCloseCount: 1,
		},
	}

	var (
		done   = make(chan struct{})
		mu     sync.Mutex
		gotErr error
		calls  atomic.Int32
	)
	mgr.NewConnection(context.Background(), stubDialer{remote: remote}, src, adapter.InboundContext{
		Destination: M.ParseSocksaddrHostPort("198.51.100.1", 80),
	}, func(err error) {
		if calls.Add(1) == 1 {
			mu.Lock()
			gotErr = err
			mu.Unlock()
			close(done)
		}
	})

	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for onClose after sourceEOF panic")
	}

	if calls.Load() != 1 {
		t.Fatalf("onClose calls = %d, want 1", calls.Load())
	}
	mu.Lock()
	err := gotErr
	mu.Unlock()
	if err == nil || !strings.Contains(err.Error(), "recovered from panic") {
		t.Fatalf("onClose err = %v, want recovered panic error", err)
	}
}
