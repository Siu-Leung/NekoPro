package dns

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/metacubex/quic-go"
	mtls "github.com/metacubex/tls"
	D "github.com/miekg/dns"
)

type testDoQServer struct {
	addr          string
	listener      *quic.Listener
	acceptedConns atomic.Int32
	cancel        context.CancelFunc
	wg            sync.WaitGroup
}

func startTestDoQServer(t *testing.T, handle func(ctx context.Context, q *D.Msg) (*D.Msg, bool)) *testDoQServer {
	t.Helper()
	stdCert := generateSelfSignedCert(t)
	cert := mtls.Certificate{
		Certificate: stdCert.Certificate,
		PrivateKey:  stdCert.PrivateKey,
	}
	tlsCfg := &mtls.Config{
		Certificates: []mtls.Certificate{cert},
		NextProtos:   []string{NextProtoDQ},
	}

	udpConn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		t.Fatalf("listen udp: %v", err)
	}
	tr := &quic.Transport{Conn: udpConn}
	tr.SetCreatedConn(true)
	ln, err := tr.Listen(tlsCfg, &quic.Config{
		MaxIncomingStreams: 64,
	})
	if err != nil {
		_ = udpConn.Close()
		t.Fatalf("quic listen: %v", err)
	}

	ctx, cancel := context.WithCancel(context.Background())
	s := &testDoQServer{
		addr:     udpConn.LocalAddr().String(),
		listener: ln,
		cancel:   cancel,
	}

	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		for {
			conn, err := ln.Accept(ctx)
			if err != nil {
				return
			}
			s.acceptedConns.Add(1)
			s.wg.Add(1)
			go func(c *quic.Conn) {
				defer s.wg.Done()
				for {
					stream, err := c.AcceptStream(ctx)
					if err != nil {
						return
					}
					s.wg.Add(1)
					go func(st *quic.Stream) {
						defer s.wg.Done()
						defer st.Close()
						var qLen uint16
						if err := binary.Read(st, binary.BigEndian, &qLen); err != nil {
							return
						}
						raw := make([]byte, qLen)
						if _, err := io.ReadFull(st, raw); err != nil {
							return
						}
						q := new(D.Msg)
						if err := q.Unpack(raw); err != nil {
							return
						}
						reply, ok := handle(st.Context(), q)
						if !ok || reply == nil {
							return
						}
						respRaw, err := reply.Pack()
						if err != nil {
							return
						}
						wire := make([]byte, 2+len(respRaw))
						binary.BigEndian.PutUint16(wire[:2], uint16(len(respRaw)))
						copy(wire[2:], respRaw)
						_, _ = st.Write(wire)
					}(stream)
				}
			}(conn)
		}
	}()

	t.Cleanup(func() {
		cancel()
		_ = ln.Close()
		_ = tr.Close()
		s.wg.Wait()
	})
	return s
}

func makeDNSReply(q *D.Msg, ip string) *D.Msg {
	resp := new(D.Msg)
	resp.SetReply(q)
	resp.Answer = append(resp.Answer, &D.A{
		Hdr: D.RR_Header{Name: q.Question[0].Name, Rrtype: D.TypeA, Class: D.ClassINET, Ttl: 60},
		A:   net.ParseIP(ip),
	})
	return resp
}

func TestDoQSingleQueryTimeoutAndCancelPreserveSharedConn(t *testing.T) {
	inFlightStarted := make(chan struct{})
	releaseInFlight := make(chan struct{})

	srv := startTestDoQServer(t, func(ctx context.Context, q *D.Msg) (*D.Msg, bool) {
		switch q.Question[0].Name {
		case "warmup.example.":
			return makeDNSReply(q, "1.1.1.1"), true
		case "inflight.example.":
			close(inFlightStarted)
			select {
			case <-releaseInFlight:
				return makeDNSReply(q, "2.2.2.2"), true
			case <-ctx.Done():
				return nil, false
			}
		case "timeout.example.", "cancel.example.":
			select {
			case <-ctx.Done():
			case <-time.After(5 * time.Second):
			}
			return nil, false
		default:
			return makeDNSReply(q, "8.8.8.8"), true
		}
	})

	doq := newDoQ(srv.addr, nil, map[string]string{
		"skip-cert-verify": "true",
	}, nil, "")
	t.Cleanup(func() { _ = doq.Close() })

	// Establish the shared QUIC connection.
	if _, err := doq.ExchangeContext(context.Background(), newDoHQuery("warmup.example")); err != nil {
		t.Fatalf("warmup DoQ query failed: %v", err)
	}
	doq.connMu.RLock()
	origConn := doq.conn
	doq.connMu.RUnlock()
	if origConn == nil {
		t.Fatal("expected cached DoQ connection after warmup")
	}

	// Start a healthy concurrent DoQ query on the shared QUIC connection.
	inFlightDone := make(chan error, 1)
	go func() {
		resp, err := doq.ExchangeContext(context.Background(), newDoHQuery("inflight.example"))
		if err == nil && (resp == nil || len(resp.Answer) == 0) {
			err = errors.New("empty DoQ answer for inflight query")
		}
		inFlightDone <- err
	}()

	select {
	case <-inFlightStarted:
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for in-flight DoQ query to reach server")
	}

	// 1. Single-query deadline exceeded must NOT close shared doq.conn.
	timeoutCtx, timeoutCancel := context.WithTimeout(context.Background(), 60*time.Millisecond)
	defer timeoutCancel()
	if _, err := doq.ExchangeContext(timeoutCtx, newDoHQuery("timeout.example")); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("expected context.DeadlineExceeded, got %v", err)
	}

	// 2. Single-query cancellation must NOT close shared doq.conn.
	cancelCtx, cancelFn := context.WithCancel(context.Background())
	go func() {
		time.Sleep(30 * time.Millisecond)
		cancelFn()
	}()
	if _, err := doq.ExchangeContext(cancelCtx, newDoHQuery("cancel.example")); !errors.Is(err, context.Canceled) {
		t.Fatalf("expected context.Canceled, got %v", err)
	}

	// 3. openStream failing due to caller ctx cancellation/timeout must NOT tear down doq.conn.
	expiredCtx, expiredCancel := context.WithCancel(context.Background())
	expiredCancel()
	if _, _, err := doq.openStream(expiredCtx, origConn); !errors.Is(err, context.Canceled) {
		t.Fatalf("expected openStream with canceled ctx to return context.Canceled, got %v", err)
	}

	doq.connMu.RLock()
	afterConn := doq.conn
	doq.connMu.RUnlock()
	if afterConn != origConn {
		t.Fatal("shared DoQ connection was replaced/cleared after single-query timeout/cancel")
	}
	if origConn.Context().Err() != nil {
		t.Fatalf("shared DoQ connection was closed after single-query timeout/cancel: %v", origConn.Context().Err())
	}

	// Healthy in-flight query must finish cleanly on the original shared connection.
	close(releaseInFlight)
	select {
	case err := <-inFlightDone:
		if err != nil {
			t.Fatalf("healthy in-flight DoQ query failed: %v", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for healthy in-flight DoQ query")
	}

	if got := srv.acceptedConns.Load(); got != 1 {
		t.Fatalf("expected server to accept exactly 1 QUIC connection, got %d", got)
	}
}

func TestDoQGetConnectionConcurrentColdStartNoDoubleDialAndCleanReplace(t *testing.T) {
	srv := startTestDoQServer(t, func(ctx context.Context, q *D.Msg) (*D.Msg, bool) {
		return makeDNSReply(q, "1.1.1.1"), true
	})

	doq := newDoQ(srv.addr, nil, map[string]string{
		"skip-cert-verify": "true",
	}, nil, "")
	t.Cleanup(func() { _ = doq.Close() })

	const workers = 16
	start := make(chan struct{})
	conns := make([]*quic.Conn, workers)
	errs := make([]error, workers)

	var wg sync.WaitGroup
	wg.Add(workers)
	for i := 0; i < workers; i++ {
		go func(idx int) {
			defer wg.Done()
			<-start
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			conns[idx], errs[idx] = doq.getConnection(ctx, true)
		}(i)
	}
	close(start)
	wg.Wait()

	var first *quic.Conn
	for i := 0; i < workers; i++ {
		if errs[i] != nil {
			t.Fatalf("worker %d getConnection failed: %v", i, errs[i])
		}
		if conns[i] == nil {
			t.Fatalf("worker %d returned nil conn", i)
		}
		if first == nil {
			first = conns[i]
		} else if conns[i] != first {
			t.Fatalf("worker %d got different QUIC conn pointer (double-dial leak)", i)
		}
	}

	// Verify the established connection works and wait for server Accept to account for it.
	if _, err := doq.ExchangeContext(context.Background(), newDoHQuery("verify1.example")); err != nil {
		t.Fatalf("verify1 ExchangeContext failed: %v", err)
	}
	if got := srv.acceptedConns.Load(); got != 1 {
		t.Fatalf("concurrent cold-start dialed %d QUIC connections, want exactly 1", got)
	}

	// Force replacement via getConnection(ctx, false): old connection must be closed cleanly.
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	replaced, err := doq.getConnection(ctx, false)
	if err != nil {
		t.Fatalf("getConnection(useCached=false) failed: %v", err)
	}
	if replaced == first {
		t.Fatal("expected getConnection(useCached=false) to dial a new connection")
	}
	if first.Context().Err() == nil {
		t.Fatal("expected replaced QUIC connection to be closed")
	}
	if replaced.Context().Err() != nil {
		t.Fatalf("expected new QUIC connection to be open, got %v", replaced.Context().Err())
	}
	if _, err := doq.ExchangeContext(context.Background(), newDoHQuery("verify2.example")); err != nil {
		t.Fatalf("verify2 ExchangeContext failed: %v", err)
	}
	if got := srv.acceptedConns.Load(); got != 2 {
		t.Fatalf("expected 2 total QUIC connections after explicit replacement, got %d", got)
	}
}

func startRawTestDoQServer(t *testing.T, writeWire func(st *quic.Stream, q *D.Msg)) *testDoQServer {
	t.Helper()
	stdCert := generateSelfSignedCert(t)
	cert := mtls.Certificate{
		Certificate: stdCert.Certificate,
		PrivateKey:  stdCert.PrivateKey,
	}
	tlsCfg := &mtls.Config{
		Certificates: []mtls.Certificate{cert},
		NextProtos:   []string{NextProtoDQ},
	}

	udpConn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		t.Fatalf("listen udp: %v", err)
	}
	tr := &quic.Transport{Conn: udpConn}
	tr.SetCreatedConn(true)
	ln, err := tr.Listen(tlsCfg, &quic.Config{
		MaxIncomingStreams: 64,
	})
	if err != nil {
		_ = udpConn.Close()
		t.Fatalf("quic listen: %v", err)
	}

	ctx, cancel := context.WithCancel(context.Background())
	s := &testDoQServer{
		addr:     udpConn.LocalAddr().String(),
		listener: ln,
		cancel:   cancel,
	}

	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		for {
			conn, err := ln.Accept(ctx)
			if err != nil {
				return
			}
			s.acceptedConns.Add(1)
			s.wg.Add(1)
			go func(c *quic.Conn) {
				defer s.wg.Done()
				for {
					stream, err := c.AcceptStream(ctx)
					if err != nil {
						return
					}
					s.wg.Add(1)
					go func(st *quic.Stream) {
						defer s.wg.Done()
						defer st.Close()
						var qLen uint16
						if err := binary.Read(st, binary.BigEndian, &qLen); err != nil {
							return
						}
						raw := make([]byte, qLen)
						if _, err := io.ReadFull(st, raw); err != nil {
							return
						}
						q := new(D.Msg)
						if err := q.Unpack(raw); err != nil {
							return
						}
						writeWire(st, q)
					}(stream)
				}
			}(conn)
		}
	}()

	t.Cleanup(func() {
		cancel()
		_ = ln.Close()
		_ = tr.Close()
		s.wg.Wait()
	})
	return s
}

func TestDoQStaleFailedConnDoesNotKillNewerHealthyConn(t *testing.T) {
	srv := startTestDoQServer(t, func(ctx context.Context, q *D.Msg) (*D.Msg, bool) {
		return makeDNSReply(q, "1.1.1.1"), true
	})

	doq := newDoQ(srv.addr, nil, map[string]string{
		"skip-cert-verify": "true",
	}, nil, "")
	t.Cleanup(func() { _ = doq.Close() })

	if _, err := doq.ExchangeContext(context.Background(), newDoHQuery("first.example")); err != nil {
		t.Fatalf("first query failed: %v", err)
	}
	doq.connMu.RLock()
	conn1 := doq.conn
	doq.connMu.RUnlock()

	// Replace conn1 with a freshly dialed conn2.
	conn2, err := doq.getConnection(context.Background(), false)
	if err != nil {
		t.Fatalf("replace connection failed: %v", err)
	}
	if conn2 == nil || conn2 == conn1 {
		t.Fatal("expected distinct conn2 after replacement")
	}

	// A stale error from conn1 must NOT close or clear healthy conn2.
	doq.closeConnWithError(conn1, io.EOF)

	doq.connMu.RLock()
	active := doq.conn
	doq.connMu.RUnlock()
	if active != conn2 {
		t.Fatal("stale failedConn cleared newer healthy doq.conn")
	}
	if conn2.Context().Err() != nil {
		t.Fatalf("stale failedConn closed newer healthy conn2: %v", conn2.Context().Err())
	}

	// Healthy conn2 continues serving queries without redialing.
	if _, err := doq.ExchangeContext(context.Background(), newDoHQuery("still-healthy.example")); err != nil {
		t.Fatalf("query on conn2 after stale closeConnWithError failed: %v", err)
	}
	if got := srv.acceptedConns.Load(); got != 2 {
		t.Fatalf("expected exactly 2 QUIC connections total, got %d", got)
	}

	// Closing with matching conn2 DOES close and clear doq.conn.
	doq.closeConnWithError(conn2, io.EOF)
	doq.connMu.RLock()
	afterClose := doq.conn
	doq.connMu.RUnlock()
	if afterClose != nil {
		t.Fatal("expected closeConnWithError(conn2, err) to clear doq.conn")
	}
	if conn2.Context().Err() == nil {
		t.Fatal("expected closeConnWithError(conn2, err) to close conn2")
	}
}

func TestDoQNonTransportErrorsPreserveSharedConn(t *testing.T) {
	srv := startRawTestDoQServer(t, func(st *quic.Stream, q *D.Msg) {
		switch q.Question[0].Name {
		case "empty.example.":
			var lenBuf [2]byte
			binary.BigEndian.PutUint16(lenBuf[:], 0)
			_, _ = st.Write(lenBuf[:])
		case "corrupt.example.":
			payload := []byte{0xde, 0xad, 0xbe}
			wire := make([]byte, 2+len(payload))
			binary.BigEndian.PutUint16(wire[:2], uint16(len(payload)))
			copy(wire[2:], payload)
			_, _ = st.Write(wire)
		default:
			reply := makeDNSReply(q, "4.4.4.4")
			raw, err := reply.Pack()
			if err != nil {
				return
			}
			wire := make([]byte, 2+len(raw))
			binary.BigEndian.PutUint16(wire[:2], uint16(len(raw)))
			copy(wire[2:], raw)
			_, _ = st.Write(wire)
		}
	})

	doq := newDoQ(srv.addr, nil, map[string]string{
		"skip-cert-verify": "true",
	}, nil, "")
	t.Cleanup(func() { _ = doq.Close() })

	if _, err := doq.ExchangeContext(context.Background(), newDoHQuery("warmup.example")); err != nil {
		t.Fatalf("warmup failed: %v", err)
	}
	doq.connMu.RLock()
	origConn := doq.conn
	doq.connMu.RUnlock()

	// 1. Local PackBuffer error must not tear down doq.conn.
	invalidLabelQuery := newDoHQuery(strings.Repeat("a", 70) + ".example")
	if _, err := doq.ExchangeContext(context.Background(), invalidLabelQuery); err == nil || !strings.Contains(err.Error(), "failed to pack") {
		t.Fatalf("expected pack error, got %v", err)
	}

	// 2. Empty response (respLen == 0) must not tear down doq.conn.
	if _, err := doq.ExchangeContext(context.Background(), newDoHQuery("empty.example")); err == nil || !strings.Contains(err.Error(), "empty response") {
		t.Fatalf("expected empty response error, got %v", err)
	}

	// 3. Corrupt DNS payload (resp.Unpack error) must not tear down doq.conn.
	if _, err := doq.ExchangeContext(context.Background(), newDoHQuery("corrupt.example")); err == nil || !strings.Contains(err.Error(), "unpacking response") {
		t.Fatalf("expected unpack error, got %v", err)
	}

	doq.connMu.RLock()
	afterConn := doq.conn
	doq.connMu.RUnlock()
	if afterConn != origConn {
		t.Fatal("non-transport DoQ errors must not replace/clear shared doq.conn")
	}
	if origConn.Context().Err() != nil {
		t.Fatalf("non-transport DoQ errors must not close shared doq.conn: %v", origConn.Context().Err())
	}

	// Follow-up valid query still uses the exact same QUIC connection.
	if _, err := doq.ExchangeContext(context.Background(), newDoHQuery("after.example")); err != nil {
		t.Fatalf("follow-up query failed: %v", err)
	}
	if got := srv.acceptedConns.Load(); got != 1 {
		t.Fatalf("expected 1 QUIC connection throughout non-transport errors, got %d", got)
	}
}

