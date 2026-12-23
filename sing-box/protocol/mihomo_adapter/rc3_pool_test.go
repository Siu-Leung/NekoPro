package mihomo_adapter

import (
	"context"
	"testing"
	"time"

	C "github.com/metacubex/mihomo/constant"
)

type rc3DummyProxy struct {
	C.ProxyAdapter
	closed chan struct{}
}

func (d *rc3DummyProxy) Close() error {
	select {
	case <-d.closed:
	default:
		close(d.closed)
	}
	return nil
}

func TestRC3ProxyPoolCloseIdleDoesNotCancelInFlightDial(t *testing.T) {
	dp := &rc3DummyProxy{closed: make(chan struct{})}
	pool := NewProxyPool(dp, func() (C.ProxyAdapter, error) { return &rc3DummyProxy{closed: make(chan struct{})}, nil })
	defer pool.Close(time.Second)

	ctx := context.Background()
	lease1, err := pool.Acquire(ctx)
	if err != nil {
		t.Fatal(err)
	}
	// First stream already established.
	if _, err := lease1.FinishStream(nil, nil, false); err != nil {
		t.Fatalf("first FinishStream: %v", err)
	}
	lease1.Release()

	// Second dial is in-flight (handshake not completed).
	lease2, err := pool.Acquire(ctx)
	if err != nil {
		t.Fatal(err)
	}
	pool.CloseIdle()
	pool.SetKeepIdleConnections(false)
	time.Sleep(50 * time.Millisecond)

	if err := lease2.Context.Err(); err != nil {
		t.Fatalf("CloseIdle canceled in-flight handshake context: %v", err)
	}
	// Complete the in-flight dial on the draining generation.
	release2, err := lease2.FinishStream(nil, nil, false)
	if err != nil {
		t.Fatalf("FinishStream after CloseIdle failed for valid in-flight dial: %v", err)
	}
	lease2.Release()
	if release2 != nil {
		release2()
	}
}
