package quic

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	stdTLS "crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"math/big"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/quic-go"
	"github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/dns/transport"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common"
	M "github.com/sagernet/sing/common/metadata"

	mDNS "github.com/miekg/dns"
)

func generateTestQUICTLSConfig(t *testing.T) *stdTLS.Config {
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
	return &stdTLS.Config{
		Certificates: []stdTLS.Certificate{{
			Certificate: [][]byte{der},
			PrivateKey:  priv,
		}},
		NextProtos: []string{"doq"},
	}
}

type countingUDPPacketDialer struct {
	dials atomic.Int32
}

func (d *countingUDPPacketDialer) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	d.dials.Add(1)
	return net.DialUDP("udp", nil, destination.UDPAddr())
}

func (d *countingUDPPacketDialer) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, net.ErrClosed
}

func TestDoQRetryInvalidatesOnlyStaleConnNotReplacementConn(t *testing.T) {
	t.Parallel()

	serverTLS := generateTestQUICTLSConfig(t)
	listener, err := quic.ListenAddr("127.0.0.1:0", serverTLS, &quic.Config{})
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()

	var accepted atomic.Int32
	conn1Established := make(chan *quic.Conn, 1)
	conn2StreamArrived := make(chan struct{})
	var conn2StreamOnce sync.Once
	releaseConn2 := make(chan struct{})

	go func() {
		for {
			qConn, acceptErr := listener.Accept(context.Background())
			if acceptErr != nil {
				return
			}
			connIdx := accepted.Add(1)
			if connIdx == 1 {
				conn1Established <- qConn
			}
			go func(c *quic.Conn, idx int32) {
				for {
					stream, streamErr := c.AcceptStream(context.Background())
					if streamErr != nil {
						return
					}
					go func(s *quic.Stream) {
						defer s.Close()
						req, readErr := transport.ReadMessage(s)
						if readErr != nil {
							return
						}
						if idx == 1 && len(req.Question) > 0 && req.Question[0].Name == "stale-hold.example." {
							// Keep stream open until conn1 is closed by the test.
							<-c.Context().Done()
							return
						}
						if idx == 2 && len(req.Question) > 0 && req.Question[0].Name == "conn2-inflight.example." {
							conn2StreamOnce.Do(func() { close(conn2StreamArrived) })
							<-releaseConn2
						}
						resp := new(mDNS.Msg)
						resp.SetReply(req)
						_ = transport.WriteMessage(s, 0, resp)
					}(stream)
				}
			}(qConn, connIdx)
		}
	}()

	clientTLS, err := tls.NewClientWithOptions(tls.ClientOptions{
		Context:       context.Background(),
		Logger:        log.NewNOPFactory().Logger(),
		ServerAddress: "127.0.0.1",
		Options: option.OutboundTLSOptions{
			Enabled:  true,
			Insecure: true,
			ALPN:     []string{"doq"},
		},
	})
	if err != nil {
		t.Fatal(err)
	}

	udpDialer := &countingUDPPacketDialer{}
	tr := &Transport{
		TransportAdapter: dns.NewTransportAdapter(C.DNSTypeQUIC, "doq-test", nil),
		dialer:           udpDialer,
		serverAddr:       M.SocksaddrFromNet(listener.Addr()),
		tlsConfig:        clientTLS,
		connection: transport.NewConnPool(transport.ConnPoolOptions[*quic.Conn]{
			Mode: transport.ConnPoolSingle,
			IsAlive: func(conn *quic.Conn) bool {
				return conn != nil && !common.Done(conn.Context())
			},
			Close: func(conn *quic.Conn, _ error) {
				conn.CloseWithError(0, "")
			},
		}),
	}
	defer tr.connection.Close()

	// Warm up conn1.
	warmup := new(mDNS.Msg).SetQuestion("warmup.example.", mDNS.TypeA)
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	if _, err := tr.Exchange(ctx, warmup); err != nil {
		cancel()
		t.Fatalf("warmup exchange failed: %v", err)
	}
	cancel()

	serverConn1 := <-conn1Established
	if got := udpDialer.dials.Load(); got != 1 {
		t.Fatalf("dials after warmup = %d, want 1", got)
	}

	// Start two concurrent queries on conn1 that both encounter a retryable error when conn1 closes.
	holdMsg1 := new(mDNS.Msg).SetQuestion("stale-hold.example.", mDNS.TypeA)
	holdMsg2 := new(mDNS.Msg).SetQuestion("stale-hold.example.", mDNS.TypeA)

	var wg sync.WaitGroup
	errs := make(chan error, 2)
	for _, msg := range []*mDNS.Msg{holdMsg1, holdMsg2} {
		wg.Add(1)
		go func(m *mDNS.Msg) {
			defer wg.Done()
			qCtx, qCancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer qCancel()
			_, qErr := tr.Exchange(qCtx, m)
			errs <- qErr
		}(msg)
	}

	// Give both streams a moment to open on conn1, then close conn1 with NoError (retryable).
	time.Sleep(50 * time.Millisecond)
	_ = serverConn1.CloseWithError(0, "idle shutdown")

	wg.Wait()
	close(errs)
	for qErr := range errs {
		if qErr != nil {
			t.Fatalf("concurrent retry on conn1 closure failed: %v", qErr)
		}
	}

	// Both retries must have converged onto a single replacement conn2 (total dials == 2),
	// NOT destroyed conn2 via t.Reset() and dialed a conn3!
	if got := udpDialer.dials.Load(); got != 2 {
		t.Fatalf("dials after concurrent conn1 retries = %d, want 2 (stale retry must not reset conn2)", got)
	}

	// Also explicitly verify an in-flight query on conn2 is undisturbed if a stale conn1 is invalidated.
	conn2Msg := new(mDNS.Msg).SetQuestion("conn2-inflight.example.", mDNS.TypeA)
	conn2Done := make(chan error, 1)
	go func() {
		qCtx, qCancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer qCancel()
		_, qErr := tr.Exchange(qCtx, conn2Msg)
		conn2Done <- qErr
	}()

	select {
	case <-conn2StreamArrived:
	case <-time.After(2 * time.Second):
		t.Fatal("conn2 in-flight query did not reach server")
	}

	// Invalidate stale conn1 (not tracked) must NOT touch active conn2.
	tr.connection.Invalidate(serverConn1, &quic.IdleTimeoutError{})
	close(releaseConn2)

	select {
	case qErr := <-conn2Done:
		if qErr != nil {
			t.Fatalf("conn2 in-flight query failed after stale conn1 invalidate: %v", qErr)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("conn2 in-flight query did not complete")
	}
	if got := udpDialer.dials.Load(); got != 2 {
		t.Fatalf("dials after stale invalidate = %d, want 2", got)
	}
}

func TestDoQSingleQueryTimeoutPropagatesCtxErrAndRetiresConnGracefully(t *testing.T) {
	t.Parallel()

	serverTLS := generateTestQUICTLSConfig(t)
	listener, err := quic.ListenAddr("127.0.0.1:0", serverTLS, &quic.Config{})
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()

	healthyArrived := make(chan struct{})
	var healthyOnce sync.Once
	releaseHealthy := make(chan struct{})
	stalledArrived := make(chan struct{})
	var stalledOnce sync.Once
	cancelArrived := make(chan struct{})
	var cancelOnce sync.Once

	go func() {
		for {
			qConn, acceptErr := listener.Accept(context.Background())
			if acceptErr != nil {
				return
			}
			go func(c *quic.Conn) {
				for {
					stream, streamErr := c.AcceptStream(context.Background())
					if streamErr != nil {
						return
					}
					go func(s *quic.Stream) {
						defer s.Close()
						req, readErr := transport.ReadMessage(s)
						if readErr != nil {
							return
						}
						var qName string
						if len(req.Question) > 0 {
							qName = req.Question[0].Name
						}
						switch qName {
						case "healthy-inflight.example.":
							healthyOnce.Do(func() { close(healthyArrived) })
							<-releaseHealthy
						case "stalled-timeout.example.":
							stalledOnce.Do(func() { close(stalledArrived) })
							<-c.Context().Done()
							return
						case "canceled.example.":
							cancelOnce.Do(func() { close(cancelArrived) })
							<-c.Context().Done()
							return
						}
						resp := new(mDNS.Msg)
						resp.SetReply(req)
						_ = transport.WriteMessage(s, 0, resp)
					}(stream)
				}
			}(qConn)
		}
	}()

	clientTLS, err := tls.NewClientWithOptions(tls.ClientOptions{
		Context:       context.Background(),
		Logger:        log.NewNOPFactory().Logger(),
		ServerAddress: "127.0.0.1",
		Options: option.OutboundTLSOptions{
			Enabled:  true,
			Insecure: true,
			ALPN:     []string{"doq"},
		},
	})
	if err != nil {
		t.Fatal(err)
	}

	var closedConns atomic.Int32
	udpDialer := &countingUDPPacketDialer{}
	tr := &Transport{
		TransportAdapter: dns.NewTransportAdapter(C.DNSTypeQUIC, "doq-timeout-test", nil),
		dialer:           udpDialer,
		serverAddr:       M.SocksaddrFromNet(listener.Addr()),
		tlsConfig:        clientTLS,
		connection: transport.NewConnPool(transport.ConnPoolOptions[*quic.Conn]{
			Mode: transport.ConnPoolSingle,
			IsAlive: func(conn *quic.Conn) bool {
				return conn != nil && !common.Done(conn.Context())
			},
			Close: func(conn *quic.Conn, _ error) {
				closedConns.Add(1)
				conn.CloseWithError(0, "")
			},
		}),
	}
	defer tr.connection.Close()

	// Warm up conn1.
	warmupCtx, warmupCancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer warmupCancel()
	if _, err := tr.Exchange(warmupCtx, new(mDNS.Msg).SetQuestion("warmup.example.", mDNS.TypeA)); err != nil {
		t.Fatalf("warmup exchange: %v", err)
	}
	if got := udpDialer.dials.Load(); got != 1 {
		t.Fatalf("dials after warmup = %d, want 1", got)
	}

	// Start a healthy concurrent query on conn1 and hold it in flight.
	healthyDone := make(chan error, 1)
	go func() {
		qCtx, qCancel := context.WithTimeout(context.Background(), 4*time.Second)
		defer qCancel()
		_, qErr := tr.Exchange(qCtx, new(mDNS.Msg).SetQuestion("healthy-inflight.example.", mDNS.TypeA))
		healthyDone <- qErr
	}()
	select {
	case <-healthyArrived:
	case <-time.After(2 * time.Second):
		t.Fatal("healthy query did not arrive on conn1")
	}

	// Run a stalled query on conn1 that hits context.DeadlineExceeded.
	stalledCtx, stalledCancel := context.WithTimeout(context.Background(), 80*time.Millisecond)
	defer stalledCancel()
	_, stalledErr := tr.Exchange(stalledCtx, new(mDNS.Msg).SetQuestion("stalled-timeout.example.", mDNS.TypeA))
	if stalledErr != context.DeadlineExceeded {
		t.Fatalf("stalled query err = %v (%T), want context.DeadlineExceeded", stalledErr, stalledErr)
	}

	// conn1 must NOT be closed yet while healthy-inflight is still running!
	if got := closedConns.Load(); got != 0 {
		t.Fatalf("conn1 was closed while healthy stream was still in flight (closedConns=%d)", got)
	}

	// A new query must dial a fresh conn2 instead of reusing the timed-out conn1.
	nextCtx, nextCancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer nextCancel()
	if _, err := tr.Exchange(nextCtx, new(mDNS.Msg).SetQuestion("next.example.", mDNS.TypeA)); err != nil {
		t.Fatalf("next query on conn2 failed: %v", err)
	}
	if got := udpDialer.dials.Load(); got != 2 {
		t.Fatalf("dials after timeout retirement = %d, want 2", got)
	}

	// Now release healthy-inflight on conn1: it must succeed AND conn1 must then close automatically!
	close(releaseHealthy)
	select {
	case hErr := <-healthyDone:
		if hErr != nil {
			t.Fatalf("healthy concurrent query on conn1 failed: %v", hErr)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("healthy concurrent query did not finish")
	}
	if got := closedConns.Load(); got != 1 {
		t.Fatalf("retired conn1 closedConns = %d, want 1 after last in-flight stream finished", got)
	}

	// Verify context.Canceled also propagates cleanly from exchange() without retiring conn2.
	cancelCtx, cancelFn := context.WithCancel(context.Background())
	cancelDone := make(chan error, 1)
	go func() {
		_, cErr := tr.Exchange(cancelCtx, new(mDNS.Msg).SetQuestion("canceled.example.", mDNS.TypeA))
		cancelDone <- cErr
	}()
	select {
	case <-cancelArrived:
	case <-time.After(2 * time.Second):
		t.Fatal("canceled query did not arrive on conn2")
	}
	cancelFn()
	select {
	case cErr := <-cancelDone:
		if cErr != context.Canceled {
			t.Fatalf("canceled query err = %v (%T), want context.Canceled", cErr, cErr)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("canceled query did not return")
	}
	if got := closedConns.Load(); got != 1 {
		t.Fatalf("conn2 should remain alive after context.Canceled, closedConns = %d, want 1", got)
	}
}
