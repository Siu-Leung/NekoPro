package masque

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/metacubex/http"
	"github.com/metacubex/quic-go"
	"github.com/metacubex/quic-go/http3"
	"github.com/metacubex/tls"
)

func TestL4ClientRedialsDeadCachedQUIC(t *testing.T) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	cert, err := GenerateCert(key)
	if err != nil {
		t.Fatal(err)
	}
	listener, err := quic.ListenAddr("127.0.0.1:0", &tls.Config{
		Certificates: []tls.Certificate{{Certificate: cert, PrivateKey: key}},
		NextProtos:   []string{http3.NextProtoH3},
	}, nil)
	if err != nil {
		t.Fatal(err)
	}

	runCtx, cancel := context.WithCancel(context.Background())
	server := &http3.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
		w.(http.Flusher).Flush()
		<-r.Context().Done()
	})}
	accepted := make(chan *quic.Conn, 4)
	serverDone := make(chan struct{})
	go func() {
		defer close(serverDone)
		var handlers sync.WaitGroup
		defer handlers.Wait()
		for {
			conn, err := listener.Accept(runCtx)
			if err != nil {
				return
			}
			handlers.Go(func() { _ = server.ServeQUICConn(conn) })
			select {
			case accepted <- conn:
			case <-runCtx.Done():
				return
			}
		}
	}()
	defer func() {
		cancel()
		_ = listener.Close()
		_ = server.Close()
		<-serverDone
	}()

	var dialCount atomic.Int32
	client := NewL4Client(runCtx, func(ctx context.Context) (net.PacketConn, *quic.Conn, error) {
		dialCount.Add(1)
		conn, err := quic.DialAddr(ctx, listener.Addr().String(), &tls.Config{
			InsecureSkipVerify: true, // the server and temporary certificate are local to this test
			NextProtos:         []string{http3.NextProtoH3},
		}, nil)
		return nil, conn, err
	})
	dial := func() *l4StreamConn {
		t.Helper()
		ctx, cancel := context.WithTimeout(runCtx, 2*time.Second)
		defer cancel()
		type result struct {
			conn net.Conn
			err  error
		}
		done := make(chan result, 1)
		go func() {
			conn, err := client.DialContext(ctx, "tcp", "127.0.0.1:443")
			done <- result{conn, err}
		}()
		select {
		case r := <-done:
			if r.err != nil {
				t.Fatalf("CONNECT: %v", r.err)
			}
			return r.conn.(*l4StreamConn)
		case <-ctx.Done():
			t.Fatal("CONNECT did not return on a dead cached QUIC connection")
			return nil
		}
	}

	first := dial()
	defer first.Close()
	second := dial()
	defer second.Close()
	if second.quicConn != first.quicConn || dialCount.Load() != 1 {
		t.Fatal("healthy QUIC connection was not reused")
	}
	select {
	case conn := <-accepted:
		if err := conn.CloseWithError(0, "end first local session"); err != nil {
			t.Fatal(err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("local server did not accept first QUIC connection")
	}
	select {
	case <-first.quicConn.Context().Done():
	case <-time.After(2 * time.Second):
		t.Fatal("local QUIC closure did not reach the client")
	}

	replacement := dial()
	defer replacement.Close()
	if replacement.quicConn == first.quicConn || dialCount.Load() != 2 {
		t.Fatal("dead QUIC connection was not replaced exactly once")
	}
	cancel()
	closed := make(chan error, 1)
	go func() { closed <- client.Close() }()
	select {
	case err := <-closed:
		if err != nil {
			t.Fatalf("close reconnected client: %v", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Close did not return after reconnect")
	}
}
