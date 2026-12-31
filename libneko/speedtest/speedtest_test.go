package speedtest

import (
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type roundTripperFunc func(*http.Request) (*http.Response, error)

func (f roundTripperFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func TestUrlTestContextCancelsPromptly(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		<-r.Context().Done()
	}))
	defer srv.Close()

	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(40*time.Millisecond, cancel)

	started := time.Now()
	_, err := UrlTestContext(ctx, srv.Client(), srv.URL, 5000, UrlTestStandard_RTT)
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("expected context.Canceled, got %v", err)
	}
	if elapsed := time.Since(started); elapsed > time.Second {
		t.Fatalf("UrlTestContext did not cancel promptly: %v", elapsed)
	}
}

func TestUrlTestHandshakeNonHTTPTransportAndNilBodySafe(t *testing.T) {
	var calls atomic.Int32
	client := &http.Client{
		Transport: roundTripperFunc(func(r *http.Request) (*http.Response, error) {
			calls.Add(1)
			return &http.Response{
				StatusCode: http.StatusNoContent,
				Body:       io.NopCloser(strings.NewReader("")),
			}, nil
		}),
	}
	ms, err := UrlTestContext(context.Background(), client, "http://example.invalid", 0, UrlTestStandard_Handshake)
	if err != nil {
		t.Fatalf("UrlTestContext(Handshake) failed: %v", err)
	}
	if ms < 0 {
		t.Fatalf("expected non-negative latency, got %d", ms)
	}
	if calls.Load() != 2 {
		t.Fatalf("calls = %d, want 2", calls.Load())
	}
}

func TestUrlTestCapsDrainAndConcurrentRaceFree(t *testing.T) {
	var bodyReadBytes atomic.Int64
	client := &http.Client{
		Transport: roundTripperFunc(func(r *http.Request) (*http.Response, error) {
			return &http.Response{
				StatusCode: http.StatusOK,
				Body: io.NopCloser(&countingBody{
					remaining: 256 << 10,
					readTotal: &bodyReadBytes,
				}),
			}, nil
		}),
	}
	if _, err := UrlTestContext(context.Background(), client, "http://example.invalid", 2000, UrlTestStandard_RTT); err != nil {
		t.Fatalf("UrlTestContext failed: %v", err)
	}
	if got := bodyReadBytes.Load(); got > 2*maxUrlTestDrainBytes {
		t.Fatalf("drained %d bytes across 2 requests, want <= %d", got, 2*maxUrlTestDrainBytes)
	}

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		time.Sleep(2 * time.Millisecond)
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()

	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			c := &http.Client{Transport: &http.Transport{}}
			if _, err := UrlTestContext(context.Background(), c, srv.URL, -1, UrlTestStandard_RTT); err != nil {
				t.Errorf("concurrent UrlTestContext error: %v", err)
			}
		}()
	}
	wg.Wait()
}

type countingBody struct {
	remaining int
	readTotal *atomic.Int64
}

func (b *countingBody) Read(p []byte) (int, error) {
	if b.remaining <= 0 {
		return 0, io.EOF
	}
	n := len(p)
	if n > b.remaining {
		n = b.remaining
	}
	for i := 0; i < n; i++ {
		p[i] = 'A'
	}
	b.remaining -= n
	b.readTotal.Add(int64(n))
	return n, nil
}

func TestTcpPingClampsNonPositiveTimeout(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			_ = c.Close()
		}
	}()

	for _, timeout := range []int32{0, -50} {
		ms, err := TcpPing(ln.Addr().String(), timeout)
		if err != nil || ms < 0 {
			t.Fatalf("TcpPing(timeout=%d) = (%d, %v), want nil err and >= 0 ms", timeout, ms, err)
		}
	}
}

func TestUrlTestStatusHandlingAndRedirectReuse(t *testing.T) {
	for _, tc := range []struct {
		status  int
		wantErr bool
	}{
		{http.StatusOK, false},
		{http.StatusNoContent, false},
		{http.StatusFound, false},
		{http.StatusForbidden, true},
		{http.StatusProxyAuthRequired, true},
		{http.StatusBadGateway, true},
		{http.StatusServiceUnavailable, true},
	} {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if tc.status == http.StatusFound {
				w.Header().Set("Location", "http://redirect-target.invalid/")
			}
			w.WriteHeader(tc.status)
			if tc.status != http.StatusNoContent {
				_, _ = w.Write([]byte(strings.Repeat("x", 4096)))
			}
		}))
		_, err := UrlTestContext(context.Background(), srv.Client(), srv.URL, 2000, UrlTestStandard_RTT)
		srv.Close()
		if (err != nil) != tc.wantErr {
			t.Errorf("status %d: err=%v, wantErr=%v", tc.status, err, tc.wantErr)
		}
	}
}
