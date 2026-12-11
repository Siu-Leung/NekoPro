package transport

import (
	"context"
	stdTLS "crypto/tls"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"

	mDNS "github.com/miekg/dns"
	"golang.org/x/net/http2"
)

type countingTLSDialer struct {
	dials     atomic.Int32
	tlsConfig *stdTLS.Config
}

func (d *countingTLSDialer) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	d.dials.Add(1)
	dialer := &stdTLS.Dialer{
		Config: d.tlsConfig.Clone(),
	}
	return dialer.DialContext(ctx, network, destination.String())
}

func (d *countingTLSDialer) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, net.ErrClosed
}

func TestHTTPSTransportSingleQueryTimeoutDoesNotAbortConcurrentInFlightQuery(t *testing.T) {
	t.Parallel()

	inflightArrived := make(chan struct{})
	var inflightArrivedOnce sync.Once
	releaseInflight := make(chan struct{})

	server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, err := io.ReadAll(r.Body)
		if err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		var req mDNS.Msg
		if err := req.Unpack(body); err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		if len(req.Question) == 0 {
			http.Error(w, "missing question", http.StatusBadRequest)
			return
		}
		switch req.Question[0].Name {
		case "slow-timeout.example.":
			<-r.Context().Done()
			return
		case "inflight-ok.example.":
			inflightArrivedOnce.Do(func() { close(inflightArrived) })
			select {
			case <-releaseInflight:
			case <-r.Context().Done():
				return
			}
		}
		resp := new(mDNS.Msg)
		resp.SetReply(&req)
		resp.Answer = []mDNS.RR{
			&mDNS.A{
				Hdr: mDNS.RR_Header{
					Name:   req.Question[0].Name,
					Rrtype: mDNS.TypeA,
					Class:  mDNS.ClassINET,
					Ttl:    60,
				},
				A: net.ParseIP("198.51.100.10"),
			},
		}
		packed, err := resp.Pack()
		if err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", MimeType)
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(packed)
	}))
	server.EnableHTTP2 = true
	server.StartTLS()
	defer server.Close()

	parsedURL, err := url.Parse(server.URL + "/dns-query")
	if err != nil {
		t.Fatal(err)
	}
	serverAddr := M.ParseSocksaddr(parsedURL.Host)
	dialer := &countingTLSDialer{
		tlsConfig: &stdTLS.Config{
			InsecureSkipVerify: true,
			NextProtos:         []string{http2.NextProtoTLS},
		},
	}

	tr := NewHTTPSRaw(
		dns.NewTransportAdapter("https", "doh-test", nil),
		logger.NOP(),
		dialer,
		parsedURL,
		make(http.Header),
		serverAddr,
		nil,
	)
	defer tr.Reset()

	tr.transportAccess.Lock()
	initialWrapper := tr.transport
	tr.transportAccess.Unlock()

	// Start a healthy concurrent query on the shared HTTP/2 connection.
	inflightMsg := new(mDNS.Msg).SetQuestion("inflight-ok.example.", mDNS.TypeA)
	type exchangeResult struct {
		resp *mDNS.Msg
		err  error
	}
	inflightDone := make(chan exchangeResult, 1)
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		resp, exErr := tr.Exchange(ctx, inflightMsg)
		inflightDone <- exchangeResult{resp: resp, err: exErr}
	}()

	select {
	case <-inflightArrived:
	case <-time.After(3 * time.Second):
		t.Fatal("in-flight query did not reach DoH server")
	}

	if got := dialer.dials.Load(); got != 1 {
		t.Fatalf("dials after in-flight query started = %d, want 1", got)
	}

	// Issue a second query with a short timeout on the SAME shared HTTP/2 connection.
	slowMsg := new(mDNS.Msg).SetQuestion("slow-timeout.example.", mDNS.TypeA)
	slowCtx, slowCancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
	_, err = tr.Exchange(slowCtx, slowMsg)
	slowCancel()
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("slow query err = %v, want context.DeadlineExceeded", err)
	}

	// Single-query timeout must swap t.transport so new queries use a fresh connection.
	tr.transportAccess.Lock()
	swappedWrapper := tr.transport
	tr.transportAccess.Unlock()
	if swappedWrapper == initialWrapper {
		t.Fatal("expected single-query DeadlineExceeded to swap t.transport wrapper")
	}

	// New query uses the fresh wrapper (new dial).
	freshMsg := new(mDNS.Msg).SetQuestion("fresh.example.", mDNS.TypeA)
	freshCtx, freshCancel := context.WithTimeout(context.Background(), 2*time.Second)
	freshResp, err := tr.Exchange(freshCtx, freshMsg)
	freshCancel()
	if err != nil {
		t.Fatalf("fresh query failed: %v", err)
	}
	if len(freshResp.Answer) != 1 {
		t.Fatalf("fresh query answers = %d, want 1", len(freshResp.Answer))
	}
	if got := dialer.dials.Load(); got != 2 {
		t.Fatalf("dials after fresh query = %d, want 2", got)
	}

	// Release the original in-flight query and verify it finishes undisturbed!
	close(releaseInflight)
	select {
	case res := <-inflightDone:
		if res.err != nil {
			t.Fatalf("concurrent in-flight DoH query was aborted by sibling timeout: %v", res.err)
		}
		if len(res.resp.Answer) != 1 {
			t.Fatalf("in-flight query answers = %d, want 1", len(res.resp.Answer))
		}
	case <-time.After(3 * time.Second):
		t.Fatal("in-flight DoH query did not complete")
	}

	// Once drained, the retired wrapper must be removed from retiredTransports and closed.
	tr.transportAccess.Lock()
	_, stillTracked := tr.retiredTransports[initialWrapper]
	tr.transportAccess.Unlock()
	if stillTracked {
		t.Fatal("expected drained retired wrapper to be removed from retiredTransports")
	}
	initialWrapper.connAccess.Lock()
	initialClosed := initialWrapper.closed
	initialWrapper.connAccess.Unlock()
	if !initialClosed {
		t.Fatal("expected drained retired wrapper to be closed")
	}
}

func TestHTTPSTransportExplicitResetAbortsInFlightQuery(t *testing.T) {
	t.Parallel()

	arrived := make(chan struct{})
	var arrivedOnce sync.Once

	server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		arrivedOnce.Do(func() { close(arrived) })
		<-r.Context().Done()
	}))
	server.EnableHTTP2 = true
	server.StartTLS()
	defer server.Close()

	parsedURL, err := url.Parse(server.URL + "/dns-query")
	if err != nil {
		t.Fatal(err)
	}
	serverAddr := M.ParseSocksaddr(parsedURL.Host)
	dialer := &countingTLSDialer{
		tlsConfig: &stdTLS.Config{
			InsecureSkipVerify: true,
			NextProtos:         []string{http2.NextProtoTLS},
		},
	}

	tr := NewHTTPSRaw(
		dns.NewTransportAdapter("https", "doh-reset-test", nil),
		logger.NOP(),
		dialer,
		parsedURL,
		make(http.Header),
		serverAddr,
		nil,
	)

	msg := new(mDNS.Msg).SetQuestion("reset.example.", mDNS.TypeA)
	done := make(chan error, 1)
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_, exErr := tr.Exchange(ctx, msg)
		done <- exErr
	}()

	select {
	case <-arrived:
	case <-time.After(3 * time.Second):
		t.Fatal("query did not reach server")
	}

	tr.Reset()

	select {
	case exErr := <-done:
		if exErr == nil {
			t.Fatal("expected explicit Reset() to abort in-flight DoH query")
		}
		if errors.Is(exErr, context.DeadlineExceeded) {
			t.Fatalf("expected immediate abort from Reset(), got timeout: %v", exErr)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("explicit Reset() did not abort in-flight DoH query")
	}
}

func TestHTTPSTransportExplicitResetAndCloseAbortRetiredWrapperInFlightQuery(t *testing.T) {
	t.Parallel()

	for _, useClose := range []bool{false, true} {
		name := "Reset"
		if useClose {
			name = "Close"
		}
		t.Run(name, func(t *testing.T) {
			t.Parallel()

			inflightArrived := make(chan struct{})
			var inflightArrivedOnce sync.Once

			server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				body, err := io.ReadAll(r.Body)
				if err != nil {
					return
				}
				var req mDNS.Msg
				if err := req.Unpack(body); err != nil || len(req.Question) == 0 {
					return
				}
				if req.Question[0].Name == "hung-inflight.example." {
					inflightArrivedOnce.Do(func() { close(inflightArrived) })
				}
				<-r.Context().Done()
			}))
			server.EnableHTTP2 = true
			server.StartTLS()
			defer server.Close()

			parsedURL, err := url.Parse(server.URL + "/dns-query")
			if err != nil {
				t.Fatal(err)
			}
			serverAddr := M.ParseSocksaddr(parsedURL.Host)
			dialer := &countingTLSDialer{
				tlsConfig: &stdTLS.Config{
					InsecureSkipVerify: true,
					NextProtos:         []string{http2.NextProtoTLS},
				},
			}

			tr := NewHTTPSRaw(
				dns.NewTransportAdapter("https", "doh-retired-reset-test", nil),
				logger.NOP(),
				dialer,
				parsedURL,
				make(http.Header),
				serverAddr,
				nil,
			)

			tr.transportAccess.Lock()
			initialWrapper := tr.transport
			tr.transportAccess.Unlock()

			// Start a hung query on initialWrapper.
			inflightDone := make(chan error, 1)
			go func() {
				ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
				defer cancel()
				_, exErr := tr.Exchange(ctx, new(mDNS.Msg).SetQuestion("hung-inflight.example.", mDNS.TypeA))
				inflightDone <- exErr
			}()

			select {
			case <-inflightArrived:
			case <-time.After(3 * time.Second):
				t.Fatal("hung in-flight query did not reach server")
			}

			// Trigger DeadlineExceeded on a second query so initialWrapper becomes a retired wrapper.
			timeoutCtx, timeoutCancel := context.WithTimeout(context.Background(), 80*time.Millisecond)
			_, err = tr.Exchange(timeoutCtx, new(mDNS.Msg).SetQuestion("slow-timeout.example.", mDNS.TypeA))
			timeoutCancel()
			if !errors.Is(err, context.DeadlineExceeded) {
				t.Fatalf("slow query err = %v, want context.DeadlineExceeded", err)
			}

			tr.transportAccess.Lock()
			_, isRetired := tr.retiredTransports[initialWrapper]
			swappedWrapper := tr.transport
			tr.transportAccess.Unlock()
			if !isRetired || swappedWrapper == initialWrapper {
				t.Fatal("expected initialWrapper to be tracked in retiredTransports after timeout swap")
			}

			// Explicit Reset() or Close() must close retired wrappers too, aborting the hung query immediately.
			if useClose {
				if err := tr.Close(); err != nil {
					t.Fatalf("Close() err = %v", err)
				}
			} else {
				tr.Reset()
			}

			select {
			case exErr := <-inflightDone:
				if exErr == nil {
					t.Fatalf("expected %s() to abort hung query on retired wrapper", name)
				}
				if errors.Is(exErr, context.DeadlineExceeded) {
					t.Fatalf("expected immediate abort from %s(), got timeout: %v", name, exErr)
				}
			case <-time.After(2 * time.Second):
				t.Fatalf("explicit %s() did not close retired wrapper / abort hung query", name)
			}

			initialWrapper.connAccess.Lock()
			initialClosed := initialWrapper.closed
			initialWrapper.connAccess.Unlock()
			if !initialClosed {
				t.Fatalf("expected initialWrapper to be closed after %s()", name)
			}
			tr.transportAccess.Lock()
			remainingRetired := len(tr.retiredTransports)
			tr.transportAccess.Unlock()
			if remainingRetired != 0 {
				t.Fatalf("expected retiredTransports to be empty after %s(), got %d", name, remainingRetired)
			}
		})
	}
}

