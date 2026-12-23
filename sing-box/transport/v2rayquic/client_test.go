//go:build with_quic

package v2rayquic

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"errors"
	"io"
	"math/big"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/common/tls"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

type echoQUICServerHandler struct{}

func (echoQUICServerHandler) NewConnectionEx(ctx context.Context, conn net.Conn, source M.Socksaddr, destination M.Socksaddr, onClose N.CloseHandlerFunc) {
	defer func() {
		_ = conn.Close()
		if onClose != nil {
			onClose(nil)
		}
	}()
	_, _ = io.Copy(conn, conn)
}

func generateSelfSignedPEM(t *testing.T) (string, string) {
	t.Helper()
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "127.0.0.1"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		IPAddresses:  []net.IP{net.ParseIP("127.0.0.1")},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &priv.PublicKey, priv)
	if err != nil {
		t.Fatal(err)
	}
	keyDER, err := x509.MarshalECPrivateKey(priv)
	if err != nil {
		t.Fatal(err)
	}
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	return string(certPEM), string(keyPEM)
}

type hookedUDPDialer struct {
	mu       sync.Mutex
	dialHook func(ctx context.Context) error
	dials    atomic.Int32
}

func (d *hookedUDPDialer) setHook(fn func(ctx context.Context) error) {
	d.mu.Lock()
	d.dialHook = fn
	d.mu.Unlock()
}

func (d *hookedUDPDialer) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	d.dials.Add(1)
	d.mu.Lock()
	hook := d.dialHook
	d.mu.Unlock()
	if hook != nil {
		if err := hook(ctx); err != nil {
			return nil, err
		}
	}
	return net.DialUDP("udp", nil, destination.UDPAddr())
}

func (d *hookedUDPDialer) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, net.ErrClosed
}

func TestClientCloseResetsInFlightAndReconnectsUntilContextCanceled(t *testing.T) {
	logger := log.NewNOPFactory().Logger()
	certPEM, keyPEM := generateSelfSignedPEM(t)

	serverCtx, cancelServer := context.WithCancel(context.Background())
	defer cancelServer()

	serverTLS, err := tls.NewServer(serverCtx, logger, option.InboundTLSOptions{
		Enabled:     true,
		Certificate: []string{certPEM},
		Key:         []string{keyPEM},
	})
	if err != nil {
		t.Fatalf("NewServer TLS: %v", err)
	}
	if err := serverTLS.Start(); err != nil {
		t.Fatalf("serverTLS.Start: %v", err)
	}
	defer serverTLS.Close()

	udpListener, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("ListenPacket: %v", err)
	}
	srv, err := NewServer(serverCtx, logger, option.V2RayQUICOptions{}, serverTLS, echoQUICServerHandler{})
	if err != nil {
		t.Fatalf("NewServer: %v", err)
	}
	if err := srv.ServePacket(udpListener); err != nil {
		t.Fatalf("ServePacket: %v", err)
	}
	defer srv.Close()

	clientCtx, cancelClient := context.WithCancel(context.Background())
	defer cancelClient()

	clientTLS, err := tls.NewClient(clientCtx, logger, "127.0.0.1", option.OutboundTLSOptions{
		Enabled:  true,
		Insecure: true,
	})
	if err != nil {
		t.Fatalf("NewClient TLS: %v", err)
	}

	dialer := &hookedUDPDialer{}
	clientTransport, err := NewClient(clientCtx, dialer, M.SocksaddrFromNet(udpListener.LocalAddr()), option.V2RayQUICOptions{}, clientTLS)
	if err != nil {
		t.Fatalf("NewClient: %v", err)
	}
	defer clientTransport.Close()

	// (a) Calling Close() while an in-flight dial is blocked aborts that dial with net.ErrClosed.
	dialStarted := make(chan struct{})
	dialer.setHook(func(ctx context.Context) error {
		close(dialStarted)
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
		t.Fatal("timed out waiting for in-flight dial to start")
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
		t.Fatal("in-flight dial did not abort when Close() was called")
	}

	// (b) Subsequent DialContext after Close() succeeds while clientCtx is still alive.
	dialer.setHook(nil)
	for round := 0; round < 2; round++ {
		stream, err := clientTransport.DialContext(context.Background())
		if err != nil {
			t.Fatalf("round %d DialContext after Close(): %v", round, err)
		}
		msg := []byte("quic-reconnect-ok")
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
		// Simulate another interface switch via Close() between rounds.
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
