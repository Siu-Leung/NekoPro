package masque

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"net"
	"sync/atomic"
	"testing"
	"time"

	"github.com/metacubex/http"
	"github.com/metacubex/quic-go"
	"github.com/metacubex/quic-go/http3"
	"github.com/metacubex/tls"
)

func TestRC3L4ClientStreamTimeoutDoesNotKillHealthyStream(t *testing.T) {
	serverKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	serverCertDER, err := GenerateCert(serverKey)
	if err != nil {
		t.Fatal(err)
	}
	serverTLS := &tls.Config{
		Certificates: []tls.Certificate{{Certificate: serverCertDER, PrivateKey: serverKey}},
		NextProtos:   []string{http3.NextProtoH3},
	}

	udpConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer udpConn.Close()

	var connCount atomic.Int32
	h3Server := &http3.Server{
		TLSConfig:  serverTLS,
		QUICConfig: &quic.Config{MaxIncomingStreams: 1},
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			connCount.Add(1)
			w.WriteHeader(http.StatusOK)
			if f, ok := w.(http.Flusher); ok {
				f.Flush()
			}
			<-r.Context().Done()
		}),
	}
	serverDone := make(chan struct{})
	go func() {
		defer close(serverDone)
		_ = h3Server.Serve(udpConn)
	}()
	defer func() {
		_ = h3Server.Close()
		<-serverDone
	}()

	runCtx, runCancel := context.WithCancel(context.Background())
	defer runCancel()

	var clientConns atomic.Int32
	client := NewL4Client(runCtx, func(ctx context.Context) (net.PacketConn, *quic.Conn, error) {
		pc, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
		if err != nil {
			return nil, nil, err
		}
		qconn, err := quic.DialEarly(ctx, pc, udpConn.LocalAddr(), &tls.Config{
			RootCAs:            nil,
			InsecureSkipVerify: true,
			ServerName:         "localhost",
			NextProtos:         []string{http3.NextProtoH3},
		}, &quic.Config{})
		if err != nil {
			_ = pc.Close()
			return nil, nil, err
		}
		clientConns.Add(1)
		return pc, qconn, nil
	})
	defer client.Close()

	// Stream A: healthy established stream.
	ctxA, cancelA := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancelA()
	connA, err := client.DialContext(ctxA, "tcp", "a.example.com:80")
	if err != nil {
		t.Fatalf("dial A: %v", err)
	}
	defer connA.Close()

	// Stream B: fresh 150ms ctx that expires inside OpenRequestStream because A holds the only stream slot.
	ctxB, cancelB := context.WithTimeout(context.Background(), 150*time.Millisecond)
	defer cancelB()
	_, errB := client.DialContext(ctxB, "tcp", "b.example.com:80")
	if errB == nil {
		t.Fatal("expected expired ctx B to fail")
	}
	time.Sleep(50 * time.Millisecond)

	// Stream A must still be alive: we can write without error and same underlay is still used.
	if _, werr := connA.Write([]byte("ping")); werr != nil {
		t.Fatalf("healthy stream A killed by single-stream timeout: %v", werr)
	}

	// Close A first to free the single server stream slot, then dial C with a bounded ctx
	// on the SAME underlying clientConn (no reconnect).
	_ = connA.Close()
	time.Sleep(50 * time.Millisecond)
	ctxC, cancelC := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancelC()
	connC, err := client.DialContext(ctxC, "tcp", "c.example.com:80")
	if err != nil {
		t.Fatalf("dial C after stream B failure: %v", err)
	}
	defer connC.Close()
	if got := clientConns.Load(); got != 1 {
		t.Fatalf("expected shared clientConn to survive stream failure (clientConns=%d, want 1)", got)
	}
}
