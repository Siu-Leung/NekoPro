package mihomo_adapter

import (
	"context"
	"errors"
	C "github.com/metacubex/mihomo/constant"
	"net"
	"testing"
	"time"
)

type poolStub struct {
	C.ProxyAdapter
	closed chan struct{}
}

func (p *poolStub) Close() error { close(p.closed); return nil }
func TestPoolGenerationIsolation(t *testing.T) {
	first := &poolStub{closed: make(chan struct{})}
	next := &poolStub{closed: make(chan struct{})}
	pool := NewProxyPool(first, func() (C.ProxyAdapter, error) { return next, nil })
	ctx := context.Background()
	acquire := func() *Lease {
		l, err := pool.Acquire(ctx)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(l.Release)
		return l
	}
	old := acquire()
	pool.Reset()
	pool.Reset()
	select {
	case <-old.Context.Done():
	case <-time.After(time.Second):
		t.Fatal("reset failed to cancel pending dial")
	}
	current := acquire()
	if current.Proxy() != next {
		t.Fatal("wrong proxy after reset")
	}
	l, r := net.Pipe()
	defer r.Close()
	if !errors.Is(old.Finish(l, nil, false), net.ErrClosed) {
		t.Fatal("late result accepted")
	}
	if l.SetDeadline(time.Time{}) == nil {
		t.Fatal("late result leaked")
	}
	if err := current.Finish(nil, nil, false); err != nil {
		t.Fatal(err)
	}
	if err := pool.Close(time.Second); err != nil {
		t.Fatal(err)
	}
	for _, p := range []*poolStub{first, next} {
		select {
		case <-p.closed:
		default:
			t.Fatal("generation not closed")
		}
	}
	if _, err := pool.Acquire(ctx); !errors.Is(err, net.ErrClosed) {
		t.Fatal("closed pool resurrected")
	}
}

func TestPoolConsecutiveHandshakeFailures(t *testing.T) {
	first := &poolStub{closed: make(chan struct{})}
	next := &poolStub{closed: make(chan struct{})}
	pool := NewProxyPool(first, func() (C.ProxyAdapter, error) { return next, nil })
	defer pool.Close(time.Second)
	for _, failure := range []bool{true, false, true, true} {
		lease, err := pool.Acquire(context.Background())
		if err != nil {
			t.Fatal(err)
		}
		if lease.Proxy() != first {
			t.Fatal("premature reset")
		}
		if failure {
			err = context.DeadlineExceeded
		}
		_ = lease.Finish(nil, err, failure)
		lease.Release()
	}
	lease, err := pool.Acquire(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	defer lease.Release()
	if lease.Proxy() != next {
		t.Fatal("stale client reused")
	}
}

func TestRotationDrainsHealthyStreams(t *testing.T) {
	for _, force := range []bool{false, true} {
		old := &poolStub{closed: make(chan struct{})}
		pool := NewProxyPool(old, nil)
		active, err := pool.Acquire(context.Background())
		if err != nil {
			t.Fatal(err)
		}
		release, err := active.FinishStream(nil, nil, false)
		active.Release()
		if err != nil {
			t.Fatal(err)
		}
		for range 2 {
			dial, err := pool.Acquire(context.Background())
			if err != nil {
				t.Fatal(err)
			}
			_ = dial.Finish(nil, context.DeadlineExceeded, true)
			dial.Release()
		}
		if len(pool.draining) != 1 || pool.current != nil {
			t.Fatal("did not drain old generation")
		}
		if force {
			pool.Reset()
		} else {
			release()
		}
		select {
		case <-old.closed:
		case <-time.After(time.Second):
			t.Fatal("did not retire drained client")
		}
		release()
		if err := pool.Close(time.Second); err != nil {
			t.Fatal(err)
		}
	}
}

func TestDeferredRepliesDriveRotation(t *testing.T) {
	old := &poolStub{closed: make(chan struct{})}
	pool := NewProxyPool(old, nil)
	defer pool.Close(time.Second)
	for _, failed := range []bool{true, false, true, true} {
		l, err := pool.Acquire(context.Background())
		if err != nil {
			t.Fatal(err)
		}
		report := l.DeferHandshake()
		release, err := l.FinishStream(nil, nil, false)
		l.Release()
		if err != nil {
			t.Fatal(err)
		}
		report(failed)
		release()
	}
	select {
	case <-old.closed:
	case <-time.After(time.Second):
		t.Fatal("lazy failures did not retire client")
	}
}
