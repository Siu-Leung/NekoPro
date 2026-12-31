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

func TestL4ClientRecoversAfterHTTP3GoAwayWithActiveStream(t *testing.T) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	cert, err := GenerateCert(key)
	if err != nil {
		t.Fatal(err)
	}
	newServer := func() (*quic.Listener, *http3.Server, context.CancelFunc, chan struct{}) {
		ln, err := quic.ListenAddr("127.0.0.1:0", &tls.Config{
			Certificates: []tls.Certificate{{Certificate: cert, PrivateKey: key}},
			NextProtos:   []string{http3.NextProtoH3},
		}, nil)
		if err != nil {
			t.Fatal(err)
		}
		sCtx, sCancel := context.WithCancel(context.Background())
		srv := &http3.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.WriteHeader(http.StatusOK)
			w.(http.Flusher).Flush()
			buf := make([]byte, 32)
			for {
				n, rErr := r.Body.Read(buf)
				if n > 0 {
					_, _ = w.Write(buf[:n])
					w.(http.Flusher).Flush()
				}
				if rErr != nil {
					return
				}
			}
		})}
		done := make(chan struct{})
		go func() {
			defer close(done)
			var wg sync.WaitGroup
			defer wg.Wait()
			for {
				conn, err := ln.Accept(sCtx)
				if err != nil {
					return
				}
				wg.Go(func() { _ = srv.ServeQUICConn(conn) })
			}
		}()
		return ln, srv, sCancel, done
	}

	ln1, srv1, cancel1, done1 := newServer()
	ln2, srv2, cancel2, done2 := newServer()
	defer func() {
		cancel1()
		cancel2()
		_ = ln1.Close()
		_ = ln2.Close()
		_ = srv1.Close()
		_ = srv2.Close()
		<-done1
		<-done2
	}()

	runCtx, runCancel := context.WithCancel(context.Background())
	defer runCancel()

	var dialCount atomic.Int32
	client := NewL4Client(runCtx, func(ctx context.Context) (net.PacketConn, *quic.Conn, error) {
		n := dialCount.Add(1)
		target := ln1.Addr().String()
		if n > 1 {
			target = ln2.Addr().String()
		}
		conn, err := quic.DialAddr(ctx, target, &tls.Config{
			InsecureSkipVerify: true,
			NextProtos:         []string{http3.NextProtoH3},
		}, nil)
		return nil, conn, err
	})
	defer func() {
		runCancel()
		_ = client.Close()
	}()

	ctx, cancel := context.WithTimeout(runCtx, 5*time.Second)
	defer cancel()

	// 1. Open long-lived stream on server 1.
	s1Raw, err := client.DialContext(ctx, "tcp", "127.0.0.1:443")
	if err != nil {
		t.Fatalf("first stream dial: %v", err)
	}
	s1 := s1Raw.(*l4StreamConn)
	defer s1.Close()

	// 2. Trigger HTTP/3 GOAWAY on server 1 while s1 remains active.
	shutdownDone := make(chan error, 1)
	go func() {
		shutdownDone <- srv1.Shutdown(context.Background())
	}()
	// Wait briefly for GOAWAY frame delivery to the client over loopback.
	time.Sleep(80 * time.Millisecond)

	// 3. New DialContext must detach the GOAWAY connection and dial server 2 instead of blackholing.
	s2Raw, err := client.DialContext(ctx, "tcp", "127.0.0.1:443")
	if err != nil {
		t.Fatalf("second stream dial after GOAWAY failed: %v", err)
	}
	s2 := s2Raw.(*l4StreamConn)
	defer s2.Close()
	if s2.quicConn == s1.quicConn || dialCount.Load() != 2 {
		t.Fatalf("expected fresh QUIC connection after GOAWAY, dialCount=%d", dialCount.Load())
	}

	// 4. Verify existing stream s1 on the draining connection is still alive and passes data!
	if _, err := s1.Write([]byte("ping")); err != nil {
		t.Fatalf("write on active draining stream s1 failed: %v", err)
	}
	echo := make([]byte, 4)
	if _, err := s1.Read(echo); err != nil || string(echo) != "ping" {
		t.Fatalf("read on active draining stream s1 = (%q, %v), want %q", echo, err, "ping")
	}
	_ = s1.Close()
	<-shutdownDone
}
