package dns

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"errors"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	mhttp "github.com/metacubex/http"
	"github.com/metacubex/quic-go"
	D "github.com/miekg/dns"
)

func newDoHQuery(name string) *D.Msg {
	m := new(D.Msg)
	m.SetQuestion(D.Fqdn(name), D.TypeA)
	return m
}

func packDNSReply(t *testing.T, req *D.Msg, ip string) []byte {
	t.Helper()
	resp := new(D.Msg)
	resp.SetReply(req)
	resp.Answer = append(resp.Answer, &D.A{
		Hdr: D.RR_Header{Name: req.Question[0].Name, Rrtype: D.TypeA, Class: D.ClassINET, Ttl: 60},
		A:   net.ParseIP(ip),
	})
	raw, err := resp.Pack()
	if err != nil {
		t.Fatalf("pack dns reply: %v", err)
	}
	return raw
}

func decodeDoHQuery(r *http.Request) (*D.Msg, error) {
	raw, err := base64.RawURLEncoding.DecodeString(r.URL.Query().Get("dns"))
	if err != nil {
		return nil, err
	}
	msg := new(D.Msg)
	if err := msg.Unpack(raw); err != nil {
		return nil, err
	}
	return msg, nil
}

func newTestH2DoHServer(t *testing.T, handler http.HandlerFunc) *httptest.Server {
	t.Helper()
	srv := httptest.NewUnstartedServer(handler)
	srv.EnableHTTP2 = true
	srv.StartTLS()
	t.Cleanup(srv.Close)
	return srv
}

func TestDoHCancelAndNonTransportErrorsPreserveSharedClientAndInFlightQueries(t *testing.T) {
	inFlightStarted := make(chan struct{})
	releaseInFlight := make(chan struct{})

	srv := newTestH2DoHServer(t, func(w http.ResponseWriter, r *http.Request) {
		q, err := decodeDoHQuery(r)
		if err != nil {
			http.Error(w, "bad dns query", http.StatusBadRequest)
			return
		}
		name := q.Question[0].Name
		switch name {
		case "warmup.example.":
			w.Header().Set("Content-Type", "application/dns-message")
			_, _ = w.Write(packDNSReply(t, q, "1.2.3.4"))
		case "inflight.example.":
			close(inFlightStarted)
			select {
			case <-releaseInFlight:
			case <-r.Context().Done():
				return
			}
			w.Header().Set("Content-Type", "application/dns-message")
			_, _ = w.Write(packDNSReply(t, q, "5.6.7.8"))
		case "cancel.example.":
			<-r.Context().Done()
		case "status500.example.":
			w.WriteHeader(http.StatusInternalServerError)
			_, _ = w.Write([]byte("server error"))
		case "status404.example.":
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte("not found"))
		case "corrupt.example.":
			w.Header().Set("Content-Type", "application/dns-message")
			_, _ = w.Write([]byte{0xde, 0xad, 0xbe})
		default:
			http.Error(w, "unexpected query", http.StatusBadRequest)
		}
	})

	doh := newDoHClient(srv.URL+"/dns-query", nil, false, map[string]string{
		"skip-cert-verify": "true",
	}, nil, "").(*dnsOverHTTPS)
	t.Cleanup(func() { _ = doh.Close() })

	// Warm up shared H2 client.
	if _, err := doh.ExchangeContext(context.Background(), newDoHQuery("warmup.example")); err != nil {
		t.Fatalf("warmup query failed: %v", err)
	}
	doh.clientMu.Lock()
	origEntry := doh.client
	doh.clientMu.Unlock()
	if origEntry == nil {
		t.Fatal("expected cached dohClientEntry after warmup")
	}

	// Start a healthy concurrent query on the shared H2 connection.
	inFlightDone := make(chan error, 1)
	go func() {
		resp, err := doh.ExchangeContext(context.Background(), newDoHQuery("inflight.example"))
		if err == nil && (resp == nil || len(resp.Answer) == 0) {
			err = errors.New("empty answer for inflight query")
		}
		inFlightDone <- err
	}()

	select {
	case <-inFlightStarted:
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for in-flight DoH query to reach server")
	}

	// 1. Single-query cancellation must not reset/close shared client.
	cancelCtx, cancelFn := context.WithCancel(context.Background())
	go func() {
		time.Sleep(30 * time.Millisecond)
		cancelFn()
	}()
	if _, err := doh.ExchangeContext(cancelCtx, newDoHQuery("cancel.example")); !errors.Is(err, context.Canceled) {
		t.Fatalf("expected context.Canceled, got %v", err)
	}

	// 2. HTTP 500 must not reset/close shared client.
	if _, err := doh.ExchangeContext(context.Background(), newDoHQuery("status500.example")); err == nil || !strings.Contains(err.Error(), "got 500") {
		t.Fatalf("expected HTTP 500 error, got %v", err)
	}

	// 3. HTTP 404 must not reset/close shared client.
	if _, err := doh.ExchangeContext(context.Background(), newDoHQuery("status404.example")); err == nil || !strings.Contains(err.Error(), "got 404") {
		t.Fatalf("expected HTTP 404 error, got %v", err)
	}

	// 4. Corrupt DNS payload (unpack error) must not reset/close shared client.
	if _, err := doh.ExchangeContext(context.Background(), newDoHQuery("corrupt.example")); err == nil || !strings.Contains(err.Error(), "unpacking response") {
		t.Fatalf("expected unpack error, got %v", err)
	}

	doh.clientMu.Lock()
	afterEntry := doh.client
	doh.clientMu.Unlock()
	if afterEntry != origEntry {
		t.Fatalf("shared DoH client was replaced on cancel/non-transport errors")
	}

	// Release healthy concurrent query and verify it finishes cleanly on the shared H2 connection.
	close(releaseInFlight)
	select {
	case err := <-inFlightDone:
		if err != nil {
			t.Fatalf("healthy in-flight DoH query was killed: %v", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for healthy in-flight DoH query")
	}
}

func TestDoHDeadlineExceededRotatesNonDestructivelyAndClosesRetiredClientOnDrain(t *testing.T) {
	inFlightStarted := make(chan struct{})
	releaseInFlight := make(chan struct{})

	var connMu sync.Mutex
	var firstConn net.Conn
	firstConnClosed := make(chan struct{})
	var firstConnCloseOnce sync.Once
	var totalConns atomic.Int32

	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		q, err := decodeDoHQuery(r)
		if err != nil {
			http.Error(w, "bad dns query", http.StatusBadRequest)
			return
		}
		switch q.Question[0].Name {
		case "inflight.example.":
			close(inFlightStarted)
			select {
			case <-releaseInFlight:
			case <-r.Context().Done():
				return
			}
			w.Header().Set("Content-Type", "application/dns-message")
			_, _ = w.Write(packDNSReply(t, q, "5.6.7.8"))
		case "timeout.example.":
			<-r.Context().Done()
		default:
			w.Header().Set("Content-Type", "application/dns-message")
			_, _ = w.Write(packDNSReply(t, q, "1.2.3.4"))
		}
	}))
	srv.EnableHTTP2 = true
	srv.Config.ConnState = func(c net.Conn, state http.ConnState) {
		connMu.Lock()
		defer connMu.Unlock()
		if state == http.StateNew {
			totalConns.Add(1)
			if firstConn == nil {
				firstConn = c
			}
		} else if state == http.StateClosed && c == firstConn {
			firstConnCloseOnce.Do(func() { close(firstConnClosed) })
		}
	}
	srv.StartTLS()
	t.Cleanup(srv.Close)

	doh := newDoHClient(srv.URL+"/dns-query", nil, false, map[string]string{
		"skip-cert-verify": "true",
	}, nil, "").(*dnsOverHTTPS)
	t.Cleanup(func() { _ = doh.Close() })

	// Warm up shared H2 client (opens firstConn).
	if _, err := doh.ExchangeContext(context.Background(), newDoHQuery("warmup.example")); err != nil {
		t.Fatalf("warmup query failed: %v", err)
	}
	doh.clientMu.Lock()
	origEntry := doh.client
	doh.clientMu.Unlock()
	if origEntry == nil {
		t.Fatal("expected cached dohClientEntry after warmup")
	}

	// Start a healthy sibling query on origEntry.
	inFlightDone := make(chan error, 1)
	go func() {
		resp, err := doh.ExchangeContext(context.Background(), newDoHQuery("inflight.example"))
		if err == nil && (resp == nil || len(resp.Answer) == 0) {
			err = errors.New("empty answer for inflight query")
		}
		inFlightDone <- err
	}()

	select {
	case <-inFlightStarted:
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for in-flight query")
	}

	// Single-query DeadlineExceeded rotates away from origEntry without killing sibling.
	timeoutCtx, timeoutCancel := context.WithTimeout(context.Background(), 60*time.Millisecond)
	defer timeoutCancel()
	if _, err := doh.ExchangeContext(timeoutCtx, newDoHQuery("timeout.example")); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("expected context.DeadlineExceeded, got %v", err)
	}

	if !origEntry.retired.Load() {
		t.Fatal("expected origEntry to be marked retired after DeadlineExceeded")
	}
	if origEntry.inFlight.Load() != 1 {
		t.Fatalf("expected origEntry.inFlight == 1 while sibling is active, got %d", origEntry.inFlight.Load())
	}

	// Subsequent query must lazily create and use a fresh client (new H2 connection).
	if _, err := doh.ExchangeContext(context.Background(), newDoHQuery("fresh.example")); err != nil {
		t.Fatalf("fresh query after DeadlineExceeded failed: %v", err)
	}
	doh.clientMu.Lock()
	freshEntry := doh.client
	doh.clientMu.Unlock()
	if freshEntry == nil || freshEntry == origEntry {
		t.Fatal("expected subsequent query to use a fresh dohClientEntry")
	}
	if got := totalConns.Load(); got < 2 {
		t.Fatalf("expected fresh client to establish a new H2 connection, totalConns=%d", got)
	}

	// Sibling query on origEntry must still be alive until released, and finish cleanly.
	close(releaseInFlight)
	select {
	case err := <-inFlightDone:
		if err != nil {
			t.Fatalf("healthy sibling query on retired DoH client was aborted: %v", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for sibling query on retired DoH client")
	}

	// Once sibling finishes, origEntry must drain to 0 and close its H2 connection (no leak).
	if got := origEntry.inFlight.Load(); got != 0 {
		t.Fatalf("expected origEntry.inFlight == 0 after drain, got %d", got)
	}
	doh.clientMu.Lock()
	_, stillTracked := doh.retiredClients[origEntry]
	doh.clientMu.Unlock()
	if stillTracked {
		t.Fatal("expected drained origEntry to be removed from doh.retiredClients")
	}
	select {
	case <-firstConnClosed:
	case <-time.After(3 * time.Second):
		t.Fatal("retired DoH H2 connection was not closed after in-flight sibling drained (H2 leak)")
	}
}

func TestDoHResetClientRefCountAndStaleEntryGuard(t *testing.T) {
	inFlightStarted := make(chan struct{})
	releaseInFlight := make(chan struct{})

	srv := newTestH2DoHServer(t, func(w http.ResponseWriter, r *http.Request) {
		q, err := decodeDoHQuery(r)
		if err != nil {
			http.Error(w, "bad dns query", http.StatusBadRequest)
			return
		}
		if q.Question[0].Name == "inflight.example." {
			close(inFlightStarted)
			select {
			case <-releaseInFlight:
			case <-r.Context().Done():
				return
			}
		}
		w.Header().Set("Content-Type", "application/dns-message")
		_, _ = w.Write(packDNSReply(t, q, "9.9.9.9"))
	})

	doh := newDoHClient(srv.URL+"/dns-query", nil, false, map[string]string{
		"skip-cert-verify": "true",
	}, nil, "").(*dnsOverHTTPS)
	t.Cleanup(func() { _ = doh.Close() })

	if _, err := doh.ExchangeContext(context.Background(), newDoHQuery("warmup.example")); err != nil {
		t.Fatalf("warmup failed: %v", err)
	}
	doh.clientMu.Lock()
	origEntry := doh.client
	doh.clientMu.Unlock()

	inFlightDone := make(chan error, 1)
	go func() {
		_, err := doh.ExchangeContext(context.Background(), newDoHQuery("inflight.example"))
		inFlightDone <- err
	}()

	select {
	case <-inFlightStarted:
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for in-flight query")
	}

	// Retire origEntry via resetClient; in-flight query must NOT be aborted.
	doh.resetClient(origEntry, io.EOF)
	if !origEntry.retired.Load() {
		t.Fatal("expected origEntry to be marked retired")
	}

	// Install fresh entry via next query.
	if _, err := doh.ExchangeContext(context.Background(), newDoHQuery("fresh.example")); err != nil {
		t.Fatalf("fresh query failed: %v", err)
	}
	doh.clientMu.Lock()
	newEntry := doh.client
	doh.clientMu.Unlock()
	if newEntry == nil || newEntry == origEntry {
		t.Fatal("expected fresh dohClientEntry after resetClient")
	}

	// Calling resetClient again with stale origEntry must NOT retire healthy newEntry.
	doh.resetClient(origEntry, io.EOF)
	doh.clientMu.Lock()
	stillNew := doh.client
	doh.clientMu.Unlock()
	if stillNew != newEntry || newEntry.retired.Load() {
		t.Fatal("expected resetClient with stale failedEntry not to retire newer healthy client")
	}

	close(releaseInFlight)
	select {
	case err := <-inFlightDone:
		if err != nil {
			t.Fatalf("in-flight query on retired DoH client failed: %v", err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for in-flight query on retired DoH client")
	}

	// Explicit ResetConnection must still clear doh.client and close immediately when idle.
	doh.ResetConnection()
	doh.clientMu.Lock()
	cleared := doh.client
	retiredCount := len(doh.retiredClients)
	doh.clientMu.Unlock()
	if cleared != nil {
		t.Fatal("expected ResetConnection to clear doh.client")
	}
	if retiredCount != 0 {
		t.Fatalf("expected idle ResetConnection to close retired entry immediately, retiredCount=%d", retiredCount)
	}
}

type countingZeroReader struct {
	remaining int64
	readBytes atomic.Int64
}

func (r *countingZeroReader) Read(p []byte) (int, error) {
	if r.remaining <= 0 {
		return 0, io.EOF
	}
	n := int64(len(p))
	if n > r.remaining {
		n = r.remaining
	}
	for i := int64(0); i < n; i++ {
		p[i] = 0
	}
	r.remaining -= n
	r.readBytes.Add(n)
	return int(n), nil
}

type staticDoHRoundTripper struct {
	statusCode int
	body       func() io.ReadCloser
}

func (rt *staticDoHRoundTripper) RoundTrip(*mhttp.Request) (*mhttp.Response, error) {
	return &mhttp.Response{
		StatusCode: rt.statusCode,
		Body:       rt.body(),
		Header:     make(mhttp.Header),
	}, nil
}

func TestDoHResponseBodySizeCapPreventsOOM(t *testing.T) {
	const hostileSize = 10 * 1024 * 1024 // 10 MiB hostile payload

	t.Run("HTTP 200 oversized body is rejected and bounded", func(t *testing.T) {
		reader := &countingZeroReader{remaining: hostileSize}
		doh := newDoHClient("https://1.1.1.1/dns-query", nil, false, nil, nil, "").(*dnsOverHTTPS)
		t.Cleanup(func() { _ = doh.Close() })

		injected := &dohClientEntry{
			client: &mhttp.Client{
				Transport: &staticDoHRoundTripper{
					statusCode: mhttp.StatusOK,
					body:       func() io.ReadCloser { return io.NopCloser(reader) },
				},
			},
		}
		doh.client = injected

		_, err := doh.ExchangeContext(context.Background(), newDoHQuery("huge.example"))
		if err == nil || !strings.Contains(err.Error(), "exceeds maximum size") {
			t.Fatalf("expected oversized response error, got %v", err)
		}
		if got := reader.readBytes.Load(); got > maxDoHResponseSize+1 {
			t.Fatalf("read %d bytes from hostile DoH response, want at most %d", got, maxDoHResponseSize+1)
		}
		if doh.client != injected {
			t.Fatal("oversized DoH response must not replace shared client")
		}
	})

	t.Run("HTTP 502 oversized body is still bounded and reports status", func(t *testing.T) {
		reader := &countingZeroReader{remaining: hostileSize}
		doh := newDoHClient("https://1.1.1.1/dns-query", nil, false, nil, nil, "").(*dnsOverHTTPS)
		t.Cleanup(func() { _ = doh.Close() })

		injected := &dohClientEntry{
			client: &mhttp.Client{
				Transport: &staticDoHRoundTripper{
					statusCode: mhttp.StatusBadGateway,
					body:       func() io.ReadCloser { return io.NopCloser(reader) },
				},
			},
		}
		doh.client = injected

		_, err := doh.ExchangeContext(context.Background(), newDoHQuery("huge502.example"))
		if err == nil || !strings.Contains(err.Error(), "got 502") {
			t.Fatalf("expected HTTP 502 error, got %v", err)
		}
		if got := reader.readBytes.Load(); got > maxDoHResponseSize+1 {
			t.Fatalf("read %d bytes from oversized 502 response, want at most %d", got, maxDoHResponseSize+1)
		}
		if doh.client != injected {
			t.Fatal("HTTP 502 response must not replace shared client")
		}
	})

	t.Run("exact maxDoHResponseSize is accepted by reader cap", func(t *testing.T) {
		doh := newDoHClient("https://1.1.1.1/dns-query", nil, false, nil, nil, "").(*dnsOverHTTPS)
		t.Cleanup(func() { _ = doh.Close() })

		// Build a valid DNS response padded with TXT records up to <= maxDoHResponseSize.
		q := newDoHQuery("ok.example")
		reply := new(D.Msg)
		reply.SetReply(q)
		reply.Id = 0 // ExchangeContext sends ID=0 per RFC 8484
		raw, err := reply.Pack()
		if err != nil {
			t.Fatalf("pack: %v", err)
		}
		injected := &dohClientEntry{
			client: &mhttp.Client{
				Transport: &staticDoHRoundTripper{
					statusCode: mhttp.StatusOK,
					body:       func() io.ReadCloser { return io.NopCloser(bytes.NewReader(raw)) },
				},
			},
		}
		doh.client = injected

		got, err := doh.ExchangeContext(context.Background(), q)
		if err != nil || got == nil {
			t.Fatalf("expected valid DNS response to succeed, got resp=%v err=%v", got, err)
		}
	})
}

type fakeTimeoutNetErr struct{}

func (fakeTimeoutNetErr) Error() string   { return "i/o timeout" }
func (fakeTimeoutNetErr) Timeout() bool   { return true }
func (fakeTimeoutNetErr) Temporary() bool { return true }

func TestDoHShouldRetryClassification(t *testing.T) {
	doh := &dnsOverHTTPS{}

	if doh.shouldRetry(nil) {
		t.Fatal("shouldRetry(nil) must be false")
	}
	if doh.shouldRetry(context.DeadlineExceeded) {
		t.Fatal("shouldRetry(context.DeadlineExceeded) must be false")
	}
	if doh.shouldRetry(&url.Error{Op: "Get", URL: "https://1.1.1.1/dns-query", Err: context.DeadlineExceeded}) {
		t.Fatal("shouldRetry(url.Error{context.DeadlineExceeded}) must be false")
	}
	if doh.shouldRetry(&url.Error{Op: "Get", URL: "https://1.1.1.1/dns-query", Err: context.Canceled}) {
		t.Fatal("shouldRetry(url.Error{context.Canceled}) must be false")
	}
	if doh.shouldRetry(&doHNonTransportError{err: errors.New("expected status 200, got 500")}) {
		t.Fatal("shouldRetry(doHNonTransportError) must be false")
	}
	if !doh.shouldRetry(fakeTimeoutNetErr{}) {
		t.Fatal("shouldRetry(transport timeout net.Error) must be true")
	}
	if !doh.shouldRetry(&quic.IdleTimeoutError{}) {
		t.Fatal("shouldRetry(quic.IdleTimeoutError) must be true")
	}
}

// generateSelfSignedCert is shared by DoQ tests in this package.
func generateSelfSignedCert(t *testing.T) tls.Certificate {
	t.Helper()
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("generate ecdsa key: %v", err)
	}
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "127.0.0.1"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		IPAddresses:  []net.IP{net.ParseIP("127.0.0.1")},
		DNSNames:     []string{"localhost"},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &priv.PublicKey, priv)
	if err != nil {
		t.Fatalf("create certificate: %v", err)
	}
	return tls.Certificate{
		Certificate: [][]byte{der},
		PrivateKey:  priv,
	}
}
