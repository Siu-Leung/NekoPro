package masque

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"io"
	"math/big"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/metacubex/http"
	"github.com/metacubex/quic-go"
	"github.com/metacubex/quic-go/http3"
	"github.com/metacubex/quic-go/quicvarint"
	"github.com/metacubex/tls"
)

func TestH2DatagramStreamRejectsOversizedCapsulePayload(t *testing.T) {
	var frame bytes.Buffer
	buf := quicvarint.Append(nil, h2DatagramCapsuleType)
	// Encode an attacker-supplied payload length above maxH2CapsulePayloadBytes (e.g. 1 GiB).
	buf = quicvarint.Append(buf, 1<<30)
	frame.Write(buf)

	stream := &h2DatagramStream{
		responseBody: io.NopCloser(&frame),
		cancel:       func() {},
	}
	_, err := stream.ReceiveDatagram(context.Background())
	if err == nil || !strings.Contains(err.Error(), "exceeds maximum") {
		t.Fatalf("ReceiveDatagram oversized payload err = %v, want exceeds maximum error", err)
	}
}

func TestConnectTunnelInvalidURITemplateReturnsErrorWithoutPanic(t *testing.T) {
	const malformedTemplate = "https://cloudflareaccess.com/{unclosed"

	if _, _, err := ConnectTunnelH2(context.Background(), nil, malformedTemplate); err == nil {
		t.Fatal("ConnectTunnelH2 expected error for malformed URI template")
	}
	if _, _, err := ConnectTunnel(context.Background(), nil, malformedTemplate); err == nil {
		t.Fatal("ConnectTunnel expected error for malformed URI template")
	}
}

func generateTestCert(t *testing.T, key *ecdsa.PrivateKey) *x509.Certificate {
	t.Helper()
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatalf("CreateCertificate: %v", err)
	}
	parsed, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatalf("ParseCertificate: %v", err)
	}
	return parsed
}

func TestPrepareTlsConfigPinsLeafCertAndRejectsEmptyChain(t *testing.T) {
	clientKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	leafKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	caKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}

	leafCert := generateTestCert(t, leafKey)
	caCert := generateTestCert(t, caKey)

	cfg, err := PrepareTlsConfig(clientKey, &leafKey.PublicKey, ConnectSNI, false)
	if err != nil {
		t.Fatalf("PrepareTlsConfig: %v", err)
	}

	if err := cfg.VerifyConnection(tls.ConnectionState{}); err == nil {
		t.Fatal("expected empty PeerCertificates to be rejected")
	}
	if err := cfg.VerifyConnection(tls.ConnectionState{PeerCertificates: []*x509.Certificate{leafCert, caCert}}); err != nil {
		t.Fatalf("expected matching leaf cert with distinct CA cert in chain to succeed, got %v", err)
	}
	if err := cfg.VerifyConnection(tls.ConnectionState{PeerCertificates: []*x509.Certificate{caCert, leafCert}}); err == nil {
		t.Fatal("expected mismatched leaf cert to fail even if trusted key appears later in chain")
	}
}

func TestPrepareTlsConfigAutoRefreshesClientCertWithClockSkew(t *testing.T) {
	clientKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	peerKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}

	var mu sync.Mutex
	now := time.Date(2026, 6, 1, 12, 0, 0, 0, time.UTC)
	nowFn := func() time.Time {
		mu.Lock()
		defer mu.Unlock()
		return now
	}

	cfg, err := prepareTlsConfig(clientKey, &peerKey.PublicKey, ConnectSNI, false, nowFn)
	if err != nil {
		t.Fatalf("prepareTlsConfig: %v", err)
	}
	if cfg.GetClientCertificate == nil {
		t.Fatal("expected GetClientCertificate to be set")
	}

	cert1, err := cfg.GetClientCertificate(nil)
	if err != nil {
		t.Fatalf("GetClientCertificate 1: %v", err)
	}
	parsed1, err := x509.ParseCertificate(cert1.Certificate[0])
	if err != nil {
		t.Fatalf("ParseCertificate 1: %v", err)
	}
	if !parsed1.NotBefore.Equal(now.Add(-5 * time.Minute)) {
		t.Fatalf("NotBefore = %v, want %v", parsed1.NotBefore, now.Add(-5*time.Minute))
	}
	if !parsed1.NotAfter.Equal(now.Add(24 * time.Hour)) {
		t.Fatalf("NotAfter = %v, want %v", parsed1.NotAfter, now.Add(24*time.Hour))
	}

	// Still well before refresh margin -> cached cert pointer should be reused.
	mu.Lock()
	now = now.Add(12 * time.Hour)
	mu.Unlock()
	cert2, err := cfg.GetClientCertificate(nil)
	if err != nil {
		t.Fatalf("GetClientCertificate 2: %v", err)
	}
	if cert2 != cert1 {
		t.Fatal("expected cached client certificate to be reused before refresh margin")
	}

	// Advance into the refresh window (23h30m from initial issue) -> must regenerate.
	mu.Lock()
	now = now.Add(11*time.Hour + 30*time.Minute)
	refreshTime := now
	mu.Unlock()
	cert3, err := cfg.GetClientCertificate(nil)
	if err != nil {
		t.Fatalf("GetClientCertificate 3: %v", err)
	}
	if cert3 == cert1 {
		t.Fatal("expected refreshed client certificate before 24h expiry")
	}
	parsed3, err := x509.ParseCertificate(cert3.Certificate[0])
	if err != nil {
		t.Fatalf("ParseCertificate 3: %v", err)
	}
	if !parsed3.NotBefore.Equal(refreshTime.Add(-5 * time.Minute)) {
		t.Fatalf("refreshed NotBefore = %v, want %v", parsed3.NotBefore, refreshTime.Add(-5*time.Minute))
	}
	if !parsed3.NotAfter.Equal(refreshTime.Add(24 * time.Hour)) {
		t.Fatalf("refreshed NotAfter = %v, want %v", parsed3.NotAfter, refreshTime.Add(24*time.Hour))
	}

	// Concurrent GetClientCertificate calls must be race-free.
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < 10; j++ {
				if _, err := cfg.GetClientCertificate(nil); err != nil {
					t.Errorf("concurrent GetClientCertificate: %v", err)
				}
			}
		}()
	}
	wg.Wait()
}

func TestL4ClientExplicitQuicConnAndStreamCleanupOnError(t *testing.T) {
	// Guard nil quicConn on l4StreamConn.
	empty := &l4StreamConn{}
	if empty.LocalAddr() != nil || empty.RemoteAddr() != nil {
		t.Fatal("expected nil LocalAddr/RemoteAddr when quicConn is nil")
	}

	serverKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	serverCertDER, err := GenerateCert(serverKey)
	if err != nil {
		t.Fatal(err)
	}
	serverTLS := &tls.Config{
		Certificates: []tls.Certificate{{
			Certificate: serverCertDER,
			PrivateKey:  serverKey,
		}},
		NextProtos: []string{http3.NextProtoH3},
	}

	udpConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer udpConn.Close()

	var allowConnect atomic.Bool
	h3Server := &http3.Server{
		TLSConfig: serverTLS,
		QUICConfig: &quic.Config{
			// Tight stream limit so leaking streams on rejected CONNECTs would stall subsequent dials.
			MaxIncomingStreams: 3,
		},
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if !allowConnect.Load() {
				w.WriteHeader(http.StatusForbidden)
				return
			}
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

	client := NewL4Client(runCtx, func(ctx context.Context) (net.PacketConn, *quic.Conn, error) {
		pc, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
		if err != nil {
			return nil, nil, err
		}
		tr := &quic.Transport{Conn: pc}
		tr.SetCreatedConn(true)
		tr.SetSingleUse(true)
		qc, err := tr.Dial(ctx, udpConn.LocalAddr(), &tls.Config{
			InsecureSkipVerify: true,
			NextProtos:         []string{http3.NextProtoH3},
		}, &quic.Config{})
		if err != nil {
			_ = pc.Close()
			return nil, nil, err
		}
		return pc, qc, nil
	})
	defer func() {
		runCancel()
		_ = client.Close()
	}()

	// Trigger more rejected CONNECT requests than MaxIncomingStreams (3) to prove streams are closed on error.
	for i := 0; i < 6; i++ {
		dialCtx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		_, err := client.DialContext(dialCtx, "tcp", "example.com:443")
		cancel()
		if err == nil || !strings.Contains(err.Error(), "403") {
			t.Fatalf("attempt %d: DialContext err = %v, want 403 error", i, err)
		}
	}

	// Now allow CONNECT and verify LocalAddr/RemoteAddr work via explicit *quic.Conn (no unsafe.Pointer).
	allowConnect.Store(true)
	dialCtx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	conn, err := client.DialContext(dialCtx, "tcp", "example.com:443")
	if err != nil {
		t.Fatalf("DialContext allowed: %v", err)
	}
	defer conn.Close()

	if conn.LocalAddr() == nil {
		t.Fatal("expected non-nil LocalAddr from l4StreamConn")
	}
	if conn.RemoteAddr() == nil || conn.RemoteAddr().String() != udpConn.LocalAddr().String() {
		t.Fatalf("RemoteAddr = %v, want %v", conn.RemoteAddr(), udpConn.LocalAddr())
	}
}
