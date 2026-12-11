package outbound

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"io"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/metacubex/mihomo/component/resolver"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/transport/masque"
	"golang.org/x/sync/semaphore"
)

type stubTargetResolver struct {
	resolver.Resolver
	v4 netip.Addr
}

func (s *stubTargetResolver) Invalid() bool {
	return true
}

func (s *stubTargetResolver) LookupIP(ctx context.Context, host string) ([]netip.Addr, error) {
	return []netip.Addr{s.v4}, nil
}

func (s *stubTargetResolver) LookupIPv4(ctx context.Context, host string) ([]netip.Addr, error) {
	return []netip.Addr{s.v4}, nil
}

func generateMasqueKeyPairB64(t *testing.T) (privB64, pubB64 string) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	privDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	pubDER, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	return base64.StdEncoding.EncodeToString(privDER), base64.StdEncoding.EncodeToString(pubDER)
}

func TestNewMasqueRejectsMalformedURITemplateAndClosesH2IdleConns(t *testing.T) {
	privB64, pubB64 := generateMasqueKeyPairB64(t)

	_, err := NewMasque(MasqueOption{
		Name:       "bad-uri",
		Server:     "162.159.198.1",
		Port:       443,
		PrivateKey: privB64,
		PublicKey:  pubB64,
		Ip:         "172.16.0.2/32",
		URI:        "https://cloudflareaccess.com/{unclosed",
	})
	if err == nil {
		t.Fatal("expected NewMasque to reject malformed RFC 6570 URI template")
	}

	h2Out, err := NewMasque(MasqueOption{
		Name:       "valid-h2",
		Server:     "162.159.198.1",
		Port:       443,
		PrivateKey: privB64,
		PublicKey:  pubB64,
		Ip:         "172.16.0.2/32",
		Network:    "h2",
	})
	if err != nil {
		t.Fatalf("NewMasque h2 failed: %v", err)
	}
	if err := h2Out.Close(); err != nil {
		t.Fatalf("h2Out.Close: %v", err)
	}
}

func TestBaseResolveUDPUsesTargetResolverBeforeDefaultResolver(t *testing.T) {
	want := netip.MustParseAddr("198.51.100.88")
	base := NewBase(BaseOption{
		Name:           "test-base",
		Type:           C.Vless,
		UDP:            true,
		Prefer:         C.IPv4Only,
		TargetResolver: &stubTargetResolver{v4: want},
	})
	meta := &C.Metadata{
		NetWork: C.UDP,
		Host:    "udp-target.example",
		DstPort: 53,
	}
	if err := base.ResolveUDP(context.Background(), meta); err != nil {
		t.Fatalf("ResolveUDP: %v", err)
	}
	if meta.DstIP != want {
		t.Fatalf("ResolveUDP DstIP = %v, want %v", meta.DstIP, want)
	}
}

type mockTunStack struct {
	ipStack
	inCh             chan []byte
	closedCh         chan struct{}
	closeOnce        sync.Once
	activeReaders    atomic.Int32
	maxActiveReaders atomic.Int32
	readerExited     chan struct{}
}

func newMockTunStack() *mockTunStack {
	return &mockTunStack{
		inCh:         make(chan []byte, 16),
		closedCh:     make(chan struct{}),
		readerExited: make(chan struct{}),
	}
}

func (m *mockTunStack) Start() error { return nil }

func (m *mockTunStack) Read(buffers [][]byte, sizes []int, offset int) (int, error) {
	cur := m.activeReaders.Add(1)
	for {
		prev := m.maxActiveReaders.Load()
		if cur <= prev || m.maxActiveReaders.CompareAndSwap(prev, cur) {
			break
		}
	}
	defer m.activeReaders.Add(-1)

	select {
	case pkt := <-m.inCh:
		n := copy(buffers[0][offset:], pkt)
		sizes[0] = n
		return 1, nil
	case <-m.closedCh:
		select {
		case <-m.readerExited:
		default:
			close(m.readerExited)
		}
		return 0, net.ErrClosed
	}
}

func (m *mockTunStack) Write(buffers [][]byte, offset int) (int, error) {
	return len(buffers), nil
}

func (m *mockTunStack) Close() error {
	m.closeOnce.Do(func() {
		close(m.closedCh)
	})
	return nil
}

type mockIpConn struct {
	writtenCh chan []byte
	closeCh   chan struct{}
	closeOnce sync.Once
	closed    atomic.Bool
}

func newMockIpConn() *mockIpConn {
	return &mockIpConn{
		writtenCh: make(chan []byte, 16),
		closeCh:   make(chan struct{}),
	}
}

func (c *mockIpConn) ReadPacket() ([]byte, error) {
	<-c.closeCh
	return nil, net.ErrClosed
}

func (c *mockIpConn) WritePacket(b []byte) ([]byte, error) {
	if c.closed.Load() {
		return nil, net.ErrClosed
	}
	cp := append([]byte(nil), b...)
	c.writtenCh <- cp
	return nil, nil
}

func (c *mockIpConn) Close() error {
	c.closeOnce.Do(func() {
		c.closed.Store(true)
		close(c.closeCh)
	})
	return nil
}

func TestMasqueReconnectSingleTunReaderNoPacketStealing(t *testing.T) {
	tun := newMockTunStack()
	conns := []*mockIpConn{
		newMockIpConn(),
		newMockIpConn(),
		newMockIpConn(),
	}
	var dialIdx atomic.Int32

	runCtx, runCancel := context.WithCancel(context.Background())
	m := &Masque{
		Base: NewBase(BaseOption{
			Name: "test-masque-reconnect",
			Type: C.Masque,
		}),
		tunDevice: tun,
		runCtx:    runCtx,
		runCancel: runCancel,
		runLock:   semaphore.NewWeighted(1),
		testDialTunnel: func(ctx context.Context) (io.Closer, masque.IpConn, error) {
			idx := int(dialIdx.Add(1) - 1)
			return io.NopCloser(nil), conns[idx], nil
		},
	}

	waitRunning := func(want bool) {
		t.Helper()
		deadline := time.Now().Add(2 * time.Second)
		for time.Now().Before(deadline) {
			if m.running.Load() == want {
				return
			}
			time.Sleep(5 * time.Millisecond)
		}
		t.Fatalf("timed out waiting for m.running == %v", want)
	}

	expectPacket := func(conn *mockIpConn, want []byte) {
		t.Helper()
		select {
		case got := <-conn.writtenCh:
			if !bytes.Equal(got, want) {
				t.Fatalf("got packet %q, want %q", got, want)
			}
		case <-time.After(2 * time.Second):
			t.Fatalf("timed out waiting for packet %q", want)
		}
	}

	// Session 1
	if err := m.run(context.Background()); err != nil {
		t.Fatalf("session 1 run: %v", err)
	}
	tun.inCh <- []byte("pkt-1")
	expectPacket(conns[0], []byte("pkt-1"))

	// Disconnect session 1 and reconnect session 2.
	_ = conns[0].Close()
	waitRunning(false)

	if err := m.run(context.Background()); err != nil {
		t.Fatalf("session 2 run: %v", err)
	}
	for _, msg := range [][]byte{[]byte("pkt-2"), []byte("pkt-3"), []byte("pkt-4")} {
		tun.inCh <- msg
		expectPacket(conns[1], msg)
	}

	// Disconnect session 2 and reconnect session 3.
	_ = conns[1].Close()
	waitRunning(false)

	if err := m.run(context.Background()); err != nil {
		t.Fatalf("session 3 run: %v", err)
	}
	for _, msg := range [][]byte{[]byte("pkt-5"), []byte("pkt-6")} {
		tun.inCh <- msg
		expectPacket(conns[2], msg)
	}

	if maxReaders := tun.maxActiveReaders.Load(); maxReaders != 1 {
		t.Fatalf("expected at most 1 concurrent TUN reader goroutine, got %d", maxReaders)
	}

	// Close must stop the single TUN reader goroutine cleanly.
	if err := m.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	select {
	case <-tun.readerExited:
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for TUN reader goroutine to exit after Close")
	}
}

type trackingResolver struct {
	resolver.Resolver
	resetCalls atomic.Int32
}

func (r *trackingResolver) ResetConnection() {
	r.resetCalls.Add(1)
}

type lifecycleTunStack struct {
	*mockTunStack
	mu                sync.Mutex
	closed            bool
	startCalls        int
	closeCalls        int
	startedAfterClose bool
}

func newLifecycleTunStack() *lifecycleTunStack {
	return &lifecycleTunStack{
		mockTunStack: newMockTunStack(),
	}
}

func (l *lifecycleTunStack) Start() error {
	l.mu.Lock()
	l.startCalls++
	if l.closed {
		l.startedAfterClose = true
	}
	l.mu.Unlock()
	return nil
}

func (l *lifecycleTunStack) Close() error {
	l.mu.Lock()
	l.closed = true
	l.closeCalls++
	l.mu.Unlock()
	return l.mockTunStack.Close()
}

func TestMasqueCloseSynchronizesWithStartLockedAndResetsResolver(t *testing.T) {
	t.Run("Close waits for in-flight startLocked and cleans up dialed session and resolver", func(t *testing.T) {
		tun := newLifecycleTunStack()
		res := &trackingResolver{}
		ipConn := newMockIpConn()
		dialEntered := make(chan struct{})
		releaseDial := make(chan struct{})

		runCtx, runCancel := context.WithCancel(context.Background())
		m := &Masque{
			Base: NewBase(BaseOption{
				Name: "test-masque-close-race",
				Type: C.Masque,
			}),
			tunDevice: tun,
			resolver:  res,
			runCtx:    runCtx,
			runCancel: runCancel,
			runLock:   semaphore.NewWeighted(1),
			testDialTunnel: func(ctx context.Context) (io.Closer, masque.IpConn, error) {
				close(dialEntered)
				<-releaseDial
				// Simulate a dial that completes right after Close canceled runCtx.
				return io.NopCloser(nil), ipConn, nil
			},
		}

		runDone := make(chan error, 1)
		go func() {
			runDone <- m.run(context.Background())
		}()

		select {
		case <-dialEntered:
		case <-time.After(2 * time.Second):
			t.Fatal("timed out waiting for startLocked to enter dial")
		}

		closeDone := make(chan error, 1)
		go func() {
			closeDone <- m.Close()
		}()

		// Close must wait on runLock until startLocked finishes; tunDevice must not be closed yet.
		select {
		case err := <-closeDone:
			t.Fatalf("Close returned prematurely while startLocked still held runLock: %v", err)
		case <-time.After(40 * time.Millisecond):
		}

		close(releaseDial)

		select {
		case err := <-runDone:
			if err == nil {
				t.Fatal("expected run() to fail after Close() canceled runCtx")
			}
		case <-time.After(2 * time.Second):
			t.Fatal("timed out waiting for run() to return")
		}

		select {
		case err := <-closeDone:
			if err != nil {
				t.Fatalf("Close failed: %v", err)
			}
		case <-time.After(2 * time.Second):
			t.Fatal("timed out waiting for Close() to return")
		}

		if !ipConn.closed.Load() {
			t.Fatal("expected dialed ipConn to be closed when startLocked observed closed Masque")
		}
		if m.activeSession.Load() != nil {
			t.Fatal("expected activeSession to be nil after Close")
		}
		if m.running.Load() {
			t.Fatal("expected running to be false after Close")
		}
		if got := res.resetCalls.Load(); got != 1 {
			t.Fatalf("expected resolver.ResetConnection() to be called once, got %d", got)
		}

		tun.mu.Lock()
		startedAfterClose := tun.startedAfterClose
		closeCalls := tun.closeCalls
		tun.mu.Unlock()
		if startedAfterClose {
			t.Fatal("tunDevice.Start() was called after tunDevice.Close()")
		}
		if closeCalls != 1 {
			t.Fatalf("expected tunDevice.Close() once, got %d", closeCalls)
		}

		// Second Close must be a safe no-op.
		if err := m.Close(); err != nil {
			t.Fatalf("second Close failed: %v", err)
		}
		if got := res.resetCalls.Load(); got != 1 {
			t.Fatalf("expected resolver.ResetConnection() to remain 1 after second Close, got %d", got)
		}
	})

	t.Run("Close before startLocked prevents tunDevice.Start", func(t *testing.T) {
		tun := newLifecycleTunStack()
		res := &trackingResolver{}

		runCtx, runCancel := context.WithCancel(context.Background())
		m := &Masque{
			Base: NewBase(BaseOption{
				Name: "test-masque-closed-before-start",
				Type: C.Masque,
			}),
			tunDevice: tun,
			resolver:  res,
			runCtx:    runCtx,
			runCancel: runCancel,
			runLock:   semaphore.NewWeighted(1),
			testDialTunnel: func(ctx context.Context) (io.Closer, masque.IpConn, error) {
				t.Error("testDialTunnel must not be called after Close")
				return io.NopCloser(nil), newMockIpConn(), nil
			},
		}

		if err := m.Close(); err != nil {
			t.Fatalf("Close: %v", err)
		}
		if err := m.run(context.Background()); err == nil {
			t.Fatal("expected run() after Close() to fail")
		}
		if err := m.startLocked(context.Background()); err == nil {
			t.Fatal("expected startLocked() after Close() to fail")
		}

		tun.mu.Lock()
		startCalls := tun.startCalls
		startedAfterClose := tun.startedAfterClose
		tun.mu.Unlock()
		if startCalls != 0 || startedAfterClose {
			t.Fatalf("expected 0 tunDevice.Start() calls after Close, got startCalls=%d startedAfterClose=%v", startCalls, startedAfterClose)
		}
		if got := res.resetCalls.Load(); got != 1 {
			t.Fatalf("expected resolver.ResetConnection() once, got %d", got)
		}
	})

	t.Run("concurrent run and Close race stress", func(t *testing.T) {
		for _, hsTimeout := range []int{0, 5} {
			for iter := 0; iter < 20; iter++ {
				tun := newLifecycleTunStack()
				res := &trackingResolver{}
				var dialedConn atomic.Pointer[mockIpConn]

				runCtx, runCancel := context.WithCancel(context.Background())
				m := &Masque{
					Base: NewBase(BaseOption{
						Name: "test-masque-race-stress",
						Type: C.Masque,
					}),
					tunDevice: tun,
					resolver:  res,
					runCtx:    runCtx,
					runCancel: runCancel,
					runLock:   semaphore.NewWeighted(1),
					option:    MasqueOption{HandshakeTimeout: hsTimeout},
					testDialTunnel: func(ctx context.Context) (io.Closer, masque.IpConn, error) {
						select {
						case <-ctx.Done():
							return nil, nil, ctx.Err()
						case <-time.After(time.Millisecond):
						}
						c := newMockIpConn()
						dialedConn.Store(c)
						return io.NopCloser(nil), c, nil
					},
				}

				start := make(chan struct{})
				var wg sync.WaitGroup
				wg.Add(2)
				go func() {
					defer wg.Done()
					<-start
					_ = m.run(context.Background())
				}()
				go func() {
					defer wg.Done()
					<-start
					_ = m.Close()
				}()
				close(start)
				wg.Wait()

				tun.mu.Lock()
				startedAfterClose := tun.startedAfterClose
				closeCalls := tun.closeCalls
				tun.mu.Unlock()
				if startedAfterClose {
					t.Fatalf("hsTimeout=%d iter=%d: tunDevice.Start() called after Close()", hsTimeout, iter)
				}
				if closeCalls != 1 {
					t.Fatalf("hsTimeout=%d iter=%d: expected 1 tunDevice.Close(), got %d", hsTimeout, iter, closeCalls)
				}
				if got := res.resetCalls.Load(); got != 1 {
					t.Fatalf("hsTimeout=%d iter=%d: expected 1 resolver.ResetConnection(), got %d", hsTimeout, iter, got)
				}
				if m.activeSession.Load() != nil {
					t.Fatalf("hsTimeout=%d iter=%d: activeSession leaked after Close()", hsTimeout, iter)
				}
				if m.running.Load() {
					t.Fatalf("hsTimeout=%d iter=%d: running remained true after Close()", hsTimeout, iter)
				}
				if c := dialedConn.Load(); c != nil && !c.closed.Load() {
					t.Fatalf("hsTimeout=%d iter=%d: dialed ipConn was not closed after Close()", hsTimeout, iter)
				}
			}
		}
	})
}
