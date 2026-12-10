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
