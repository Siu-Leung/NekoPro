package v2raygrpc

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

type echoGRPCServerHandler struct{}

func (echoGRPCServerHandler) NewConnectionEx(ctx context.Context, conn net.Conn, source M.Socksaddr, destination M.Socksaddr, onClose N.CloseHandlerFunc) {
	defer func() {
		_ = conn.Close()
		if onClose != nil {
			onClose(nil)
		}
	}()
	_, _ = io.Copy(conn, conn)
}

type hookedTCPDialer struct {
	mu       sync.Mutex
	dialHook func(ctx context.Context) error
	dials    atomic.Int32
}

func (d *hookedTCPDialer) setHook(fn func(ctx context.Context) error) {
	d.mu.Lock()
	d.dialHook = fn
	d.mu.Unlock()
}

func (d *hookedTCPDialer) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	d.dials.Add(1)
	d.mu.Lock()
	hook := d.dialHook
	d.mu.Unlock()
	if hook != nil {
		if err := hook(ctx); err != nil {
			return nil, err
		}
	}
	var stdDialer net.Dialer
	return stdDialer.DialContext(ctx, network, destination.String())
}

func (d *hookedTCPDialer) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, net.ErrClosed
}

func TestClientCloseResetsInFlightAndReconnectsUntilContextCanceled(t *testing.T) {
	logger := log.NewNOPFactory().Logger()

	serverCtx, cancelServer := context.WithCancel(context.Background())
	defer cancelServer()

	tcpListener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("net.Listen: %v", err)
	}
	defer tcpListener.Close()

	grpcOptions := option.V2RayGRPCOptions{ServiceName: "GunTest"}
	srv, err := NewServer(serverCtx, logger, grpcOptions, nil, echoGRPCServerHandler{})
	if err != nil {
		t.Fatalf("NewServer: %v", err)
	}
	go func() {
		_ = srv.Serve(tcpListener)
	}()
	defer srv.Close()

	clientCtx, cancelClient := context.WithCancel(context.Background())
	defer cancelClient()

	dialer := &hookedTCPDialer{}
	clientTransport, err := NewClient(clientCtx, dialer, M.SocksaddrFromNet(tcpListener.Addr()), grpcOptions, nil)
	if err != nil {
		t.Fatalf("NewClient: %v", err)
	}
	defer clientTransport.Close()

	// (a) Calling Close() while an in-flight dial is blocked aborts that dial with net.ErrClosed.
	dialStarted := make(chan struct{})
	var startOnce sync.Once
	dialer.setHook(func(ctx context.Context) error {
		startOnce.Do(func() { close(dialStarted) })
		<-ctx.Done()
		return ctx.Err()
	})

	inFlightErr := make(chan error, 1)
	go func() {
		conn, dErr := clientTransport.DialContext(context.Background())
		if conn != nil {
			_ = conn.Close()
		}
		inFlightErr <- dErr
	}()

	select {
	case <-dialStarted:
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for in-flight gRPC dial to start")
	}

	if err := clientTransport.Close(); err != nil {
		t.Fatalf("Close during in-flight dial: %v", err)
	}

	select {
	case dErr := <-inFlightErr:
		if !errors.Is(dErr, net.ErrClosed) {
			t.Fatalf("in-flight dial aborted by Close() err = %v, want net.ErrClosed", dErr)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("in-flight gRPC dial did not abort when Close() was called")
	}

	// (b) Subsequent DialContext after Close() succeeds while clientCtx is still alive.
	dialer.setHook(nil)
	for round := 0; round < 2; round++ {
		stream, err := clientTransport.DialContext(context.Background())
		if err != nil {
			t.Fatalf("round %d DialContext after Close(): %v", round, err)
		}
		msg := []byte("grpc-reconnect-ok")
		if _, err := stream.Write(msg); err != nil {
			_ = stream.Close()
			t.Fatalf("round %d Write: %v", round, err)
		}
		reply := make([]byte, len(msg))
		if _, err := io.ReadFull(stream, reply); err != nil {
			_ = stream.Close()
			t.Fatalf("round %d ReadFull: %v", round, err)
		}
		if !bytes.Equal(reply, msg) {
			_ = stream.Close()
			t.Fatalf("round %d echo = %q, want %q", round, reply, msg)
		}
		_ = stream.Close()
		if err := clientTransport.Close(); err != nil {
			t.Fatalf("round %d Close(): %v", round, err)
		}
	}

	// Once c.ctx is canceled (permanent shutdown), DialContext must fail with context.Canceled.
	cancelClient()
	if _, err := clientTransport.DialContext(context.Background()); !errors.Is(err, context.Canceled) {
		t.Fatalf("DialContext after clientCtx cancel err = %v, want context.Canceled", err)
	}
}
