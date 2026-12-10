package rule

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/service"
)

func TestRemoteRuleSetFetchEnforcesSizeLimit(t *testing.T) {
	origMax := maxRemoteRuleSetSize
	maxRemoteRuleSetSize = 128
	t.Cleanup(func() { maxRemoteRuleSetSize = origMax })

	t.Run("known ContentLength over limit", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			payload := strings.Repeat("a", 256)
			w.Header().Set("Content-Length", "256")
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(payload))
		}))
		defer srv.Close()

		ctx := service.ContextWithDefaultRegistry(context.Background())
		transport := &testHTTPTransport{Transport: srv.Client().Transport.(*http.Transport).Clone()}
		service.MustRegister[adapter.HTTPClientManager](ctx, &testHTTPClientManager{transport: transport})

		rs, err := NewRemoteRuleSet(ctx, log.NewNOPFactory().Logger(), "oversized-known", option.RuleSet{
			Type:   C.RuleSetTypeRemote,
			Tag:    []string{"oversized-known"},
			Format: C.RuleSetFormatSource,
			RemoteOptions: option.RemoteRuleSet{
				URL: srv.URL,
			},
		})
		if err != nil {
			t.Fatal(err)
		}
		defer rs.Close()

		err = rs.StartContext(context.Background(), &adapter.HTTPStartContext{})
		if err == nil || !strings.Contains(err.Error(), "exceeds maximum size") {
			t.Fatalf("err = %v, want exceeds maximum size", err)
		}
	})

	t.Run("chunked body over limit", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			flusher, _ := w.(http.Flusher)
			w.WriteHeader(http.StatusOK)
			for i := 0; i < 4; i++ {
				_, _ = w.Write([]byte(strings.Repeat("b", 64)))
				if flusher != nil {
					flusher.Flush()
				}
			}
		}))
		defer srv.Close()

		ctx := service.ContextWithDefaultRegistry(context.Background())
		transport := &testHTTPTransport{Transport: srv.Client().Transport.(*http.Transport).Clone()}
		service.MustRegister[adapter.HTTPClientManager](ctx, &testHTTPClientManager{transport: transport})

		rs, err := NewRemoteRuleSet(ctx, log.NewNOPFactory().Logger(), "oversized-chunked", option.RuleSet{
			Type:   C.RuleSetTypeRemote,
			Tag:    []string{"oversized-chunked"},
			Format: C.RuleSetFormatSource,
			RemoteOptions: option.RemoteRuleSet{
				URL: srv.URL,
			},
		})
		if err != nil {
			t.Fatal(err)
		}
		defer rs.Close()

		err = rs.StartContext(context.Background(), &adapter.HTTPStartContext{})
		if err == nil || !strings.Contains(err.Error(), "exceeds maximum size") {
			t.Fatalf("err = %v, want exceeds maximum size", err)
		}
	})
}

func TestRemoteRuleSetFetchEnforcesTimeout(t *testing.T) {
	origTimeout := remoteRuleSetFetchTimeout
	remoteRuleSetFetchTimeout = 80 * time.Millisecond
	t.Cleanup(func() { remoteRuleSetFetchTimeout = origTimeout })

	unblock := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		select {
		case <-unblock:
		case <-r.Context().Done():
		}
	}))
	defer func() {
		close(unblock)
		srv.Close()
	}()

	ctx := service.ContextWithDefaultRegistry(context.Background())
	transport := &testHTTPTransport{Transport: srv.Client().Transport.(*http.Transport).Clone()}
	service.MustRegister[adapter.HTTPClientManager](ctx, &testHTTPClientManager{transport: transport})

	rs, err := NewRemoteRuleSet(ctx, log.NewNOPFactory().Logger(), "stalled", option.RuleSet{
		Type:   C.RuleSetTypeRemote,
		Tag:    []string{"stalled"},
		Format: C.RuleSetFormatSource,
		RemoteOptions: option.RemoteRuleSet{
			URL: srv.URL,
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer rs.Close()

	start := time.Now()
	err = rs.StartContext(context.Background(), &adapter.HTTPStartContext{})
	elapsed := time.Since(start)
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("err = %v, want context.DeadlineExceeded", err)
	}
	if elapsed > 2*time.Second {
		t.Fatalf("fetch took too long: %v", elapsed)
	}
}
