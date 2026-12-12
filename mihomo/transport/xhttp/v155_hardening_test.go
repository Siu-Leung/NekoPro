package xhttp

import (
	"context"
	"io"
	"math"
	"sync"
	"testing"

	"github.com/metacubex/http"
)

func TestRangeRandOverflowAndNegativeGuards(t *testing.T) {
	r := Range{Min: 0, Max: math.MaxInt}
	v := r.Rand()
	if v < 0 {
		t.Fatalf("Range.Rand() returned negative value %d for MaxInt range", v)
	}
	neg := Range{Min: -50, Max: -10}
	if got := neg.Rand(); got < -50 || got > -10 {
		t.Fatalf("expected value in [-50, -10], got %d", got)
	}
	if _, err := ParseRange("-5-10", "1-2"); err == nil {
		t.Fatalf("expected ParseRange to reject negative range")
	}
}

func TestXPaddingAndSessionLengthBounds(t *testing.T) {
	cfg := &Config{
		XPaddingBytes: "100000-200000",
	}
	if _, err := cfg.GetNormalizedXPaddingBytes(); err == nil {
		t.Fatalf("expected error when x-padding-bytes exceeds limit 65535")
	}

	badSessionCfg := &Config{
		SessionTable:  "Base62",
		SessionLength: "16-100000",
	}
	if _, err := badSessionCfg.GetGenerateSessionID(); err == nil {
		t.Fatalf("expected error when session-length exceeds maxSessionLength")
	}
}

func TestReuseManagerConcurrentGetAndReleaseRaceFree(t *testing.T) {
	mgr, err := NewReuseManager(&ReuseConfig{
		MaxConcurrency: "1-2",
		MaxConnections: "2-4",
		CMaxReuseTimes: "2-4",
	}, func() http.RoundTripper {
		return &http.Transport{}
	})
	if err != nil {
		t.Fatalf("NewReuseManager: %v", err)
	}

	var wg sync.WaitGroup
	for i := 0; i < 16; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < 25; j++ {
				rt := mgr.GetTransport()
				if rt == nil {
					t.Errorf("got nil ReuseTransport")
					return
				}
				if closer, ok := rt.(io.Closer); ok {
					_ = closer.Close()
				}
			}
		}()
	}
	wg.Wait()
	_ = mgr.Close()
}

func TestDialStreamOneCancelledContextDoesNotDeadlock(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	c, err := NewClient(&Config{Path: "/test", Mode: "stream-one"}, func() http.RoundTripper {
		return roundTripperFunc(func(req *http.Request) (*http.Response, error) {
			return nil, context.Canceled
		})
	}, nil, false)
	if err != nil {
		t.Fatalf("NewClient: %v", err)
	}
	defer c.Close()
	if _, err := c.Dial(ctx); err == nil {
		t.Fatalf("expected error on cancelled context")
	}
}

type roundTripperFunc func(*http.Request) (*http.Response, error)

func (f roundTripperFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }
