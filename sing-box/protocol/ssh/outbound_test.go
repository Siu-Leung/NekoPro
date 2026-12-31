package ssh

import (
	"context"
	"errors"
	"net"
	"testing"
	"time"

	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	"golang.org/x/crypto/ssh"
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

func TestSSHConnectWithCanceledContextDoesNotSpawnHandshake(t *testing.T) {
	d := &pendingDialer{started: make(chan struct{}, 1)}
	s := &Outbound{dialer: d}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := s.connect(ctx); !errors.Is(err, context.Canceled) {
		t.Fatalf("expected context.Canceled, got %v", err)
	}
	select {
	case <-d.started:
		t.Fatal("canceled context must not spawn detached SSH handshake")
	case <-time.After(30 * time.Millisecond):
	}
}

func TestSSHNewOutboundRejectsEmptyHostKey(t *testing.T) {
	_, err := NewOutbound(context.Background(), nil, nil, "ssh-test", option.SSHOutboundOptions{})
	if err == nil {
		t.Fatal("expected NewOutbound to reject missing host_key")
	}
}

func TestSSHStaleWaiterCancelDoesNotCloseNewerClient(t *testing.T) {
	s := &Outbound{closeIdle: true}
	attemptA := &sshHandshake{done: make(chan struct{}), waiters: 1}
	attemptB := &sshHandshake{done: make(chan struct{}), waiters: 1}
	c1, c2 := net.Pipe()
	defer c1.Close()
	defer c2.Close()

	// Simulate attemptB having published a new healthy client while attemptA's stale waiter cancels.
	clientB := new(ssh.Client)
	attemptB.client = clientB
	s.client = clientB
	s.clientConn = c1
	s.clientAttempt = attemptB
	s.streams = 0

	// Stale waiter from attemptA (attemptA.client == nil) decrements waiters under closeIdle.
	s.clientAccess.Lock()
	attemptA.waiters--
	var orphanConn net.Conn
	if s.closeIdle && attemptA.waiters == 0 && attemptA.client != nil && s.client == attemptA.client && s.streams == 0 {
		orphanConn = s.clientConn
		s.client, s.clientConn, s.clientAttempt = nil, nil, nil
	}
	s.clientAccess.Unlock()
	if orphanConn != nil || s.client != clientB {
		t.Fatal("stale attemptA waiter closed attemptB's healthy client")
	}

	// CloseIdleConnections must also refrain from closing while attemptB still has an unclaimed waiter.
	s.CloseIdleConnections()
	if s.client != clientB {
		t.Fatal("CloseIdleConnections dropped client with unclaimed waking waiter")
	}

	// Once attemptB's waiter cancels (attemptB.waiters -> 0) with streams == 0, CloseIdleConnections cleans up.
	s.clientAccess.Lock()
	attemptB.waiters--
	s.clientAccess.Unlock()
	s.CloseIdleConnections()
	if s.client != nil {
		t.Fatal("CloseIdleConnections failed to close truly idle client")
	}
}
