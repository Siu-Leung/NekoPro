package ssh

import (
	"context"
	"errors"
	"net"
	"testing"
	"time"

	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

type pendingDialer struct {
	N.Dialer
	started chan struct{}
}

func (d *pendingDialer) DialContext(ctx context.Context, _ string, _ M.Socksaddr) (net.Conn, error) {
	d.started <- struct{}{}
	<-ctx.Done()
	return nil, ctx.Err()
}

func TestResetCancelsSSHHandshakeAndAllowsNewDial(t *testing.T) {
	d := &pendingDialer{started: make(chan struct{}, 2)}
	s := &Outbound{dialer: d}
	done := make(chan error, 2)
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	for _, permanent := range []bool{false, true} {
		go func() { _, err := s.connect(ctx); done <- err }()
		select {
		case <-d.started:
		case <-ctx.Done():
			t.Fatal("stale handshake blocked new dial")
		}
		if permanent {
			_ = s.reset(true)
		} else {
			s.InterfaceUpdated(ctx)
		}
		select {
		case err := <-done:
			if !errors.Is(err, net.ErrClosed) {
				t.Fatalf("stale result %v", err)
			}
		case <-time.After(time.Second):
			t.Fatal("reset blocked")
		}
	}
	if _, err := s.connect(ctx); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("restarted after close: %v", err)
	}
}
