package mihomo_adapter

import (
	"context"
	"errors"
	"net"
	"testing"
	"time"

	C "github.com/metacubex/mihomo/constant"
)

func acquirePoolLease(t *testing.T, pool *ProxyPool) *Lease {
	t.Helper()
	lease, err := pool.Acquire(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(lease.Release)
	return lease
}

func waitPoolProxyClosed(t *testing.T, proxy *poolStub) {
	t.Helper()
	select {
	case <-proxy.closed:
	case <-time.After(2 * time.Second):
		t.Fatal("retired proxy was not closed")
	}
}

func TestPoolHardRetirementOverridesGracefulDrain(t *testing.T) {
	for _, shutdown := range []struct {
		name string
		run  func(*ProxyPool) error
	}{
		{"Reset", func(p *ProxyPool) error { p.Reset(); return nil }},
		{"Close", func(p *ProxyPool) error { return p.Close(time.Second) }},
	} {
		t.Run(shutdown.name, func(t *testing.T) {
			old := &poolStub{closed: make(chan struct{})}
			fresh := &poolStub{closed: make(chan struct{})}
			pool := NewProxyPool(old, func() (C.ProxyAdapter, error) { return fresh, nil })
			t.Cleanup(func() { _ = pool.Close(time.Second) })
			late := acquirePoolLease(t, pool)
			pool.CloseIdle()
			current := acquirePoolLease(t, pool)
			if current.Proxy() != fresh {
				t.Fatal("graceful retirement did not detach old generation")
			}
			if err := late.generation.ctx.Err(); err != nil {
				t.Fatalf("graceful retirement canceled in-flight dial: %v", err)
			}

			// Delay the lease's child-context cancellation callback until after FinishStream
			// (AfterFunc scheduling is asynchronous). Canceling the generation must
			// reject the result synchronously even while the lease context is still live.
			if !late.stop() {
				t.Fatal("dial canceled before hard retirement")
			}
			if err := shutdown.run(pool); err != nil {
				t.Fatal(err)
			}
			waitPoolProxyClosed(t, old)
			if err := late.Context.Err(); err != nil {
				t.Fatalf("test requires a live child context: %v", err)
			}

			conn, peer := net.Pipe()
			defer peer.Close()
			defer conn.Close()
			if release, err := late.FinishStream(conn, nil, false); !errors.Is(err, net.ErrClosed) || release != nil {
				t.Fatalf("FinishStream after hard retirement = (release=%t, %v), want (nil, net.ErrClosed)", release != nil, err)
			}
			if conn.SetDeadline(time.Time{}) == nil {
				t.Fatal("stale dial connection was not closed")
			}
		})
	}
}

func TestPoolLastStreamCloseLetsConcurrentDialFinish(t *testing.T) {
	old := &poolStub{closed: make(chan struct{})}
	fresh := &poolStub{closed: make(chan struct{})}
	pool := NewProxyPool(old, func() (C.ProxyAdapter, error) { return fresh, nil })
	t.Cleanup(func() { _ = pool.Close(time.Second) })
	pool.SetKeepIdleConnections(false)

	short := acquirePoolLease(t, pool)
	pending := acquirePoolLease(t, pool)
	releaseShort, err := short.FinishStream(nil, nil, false)
	if err != nil {
		t.Fatal(err)
	}
	short.Release()
	releaseShort()

	if err := pending.generation.ctx.Err(); err != nil {
		t.Fatalf("closing last stream canceled concurrent dial: %v", err)
	}
	newLease := acquirePoolLease(t, pool)
	if newLease.Proxy() != fresh {
		t.Fatal("new dial reused a draining proxy")
	}
	conn, peer := net.Pipe()
	defer peer.Close()
	defer conn.Close()
	releasePending, err := pending.FinishStream(conn, nil, false)
	if err != nil {
		t.Fatalf("in-flight dial failed after last stream closed: %v", err)
	}
	pending.Release()
	if err := pending.generation.ctx.Err(); err != nil {
		t.Fatalf("generation canceled with a live stream: %v", err)
	}
	select {
	case <-old.closed:
		t.Fatal("proxy closed while the finished dial was still active")
	default:
	}
	_ = conn.Close()
	releasePending()
	waitPoolProxyClosed(t, old)
	select {
	case <-fresh.closed:
		t.Fatal("drain also closed the replacement proxy")
	default:
	}
}
