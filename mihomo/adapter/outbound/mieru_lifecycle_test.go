package outbound

import (
	"context"
	"errors"
	"io"
	"net"
	"net/netip"
	"sync"
	"testing"
	"time"

	mieruclient "github.com/enfein/mieru/v3/apis/client"
	"github.com/metacubex/mihomo/component/resolver"
	C "github.com/metacubex/mihomo/constant"
	D "github.com/miekg/dns"
)

type fakeMieruLifecycleClient struct {
	mu               sync.Mutex
	cfg              *mieruclient.ClientConfig
	running          bool
	stopped          bool
	startCount       int
	stopCount        int
	startedAfterStop bool
	dialHook         func()
}

func newFakeMieruLifecycleClient(cfg *mieruclient.ClientConfig) *fakeMieruLifecycleClient {
	return &fakeMieruLifecycleClient{cfg: cfg}
}

func (f *fakeMieruLifecycleClient) Load() (*mieruclient.ClientConfig, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.cfg == nil {
		return nil, mieruclient.ErrNoClientConfig
	}
	copyCfg := *f.cfg
	return &copyCfg, nil
}

func (f *fakeMieruLifecycleClient) Store(cfg *mieruclient.ClientConfig) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	copyCfg := *cfg
	f.cfg = &copyCfg
	return nil
}

func (f *fakeMieruLifecycleClient) Start() error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.startCount++
	if f.stopped {
		f.startedAfterStop = true
	}
	f.running = true
	return nil
}

func (f *fakeMieruLifecycleClient) Stop() error {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.stopCount++
	f.running = false
	f.stopped = true
	return nil
}

func (f *fakeMieruLifecycleClient) IsRunning() bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.running
}

func (f *fakeMieruLifecycleClient) DialContext(ctx context.Context, addr net.Addr) (net.Conn, error) {
	if f.dialHook != nil {
		f.dialHook()
	}
	f.mu.Lock()
	running := f.running
	f.mu.Unlock()
	if !running {
		return nil, net.ErrClosed
	}
	c1, c2 := net.Pipe()
	_ = c2.Close()
	return c1, nil
}

type blockingUDPResolver struct {
	entered chan struct{}
	release chan struct{}
	once    sync.Once
}

var _ resolver.Resolver = (*blockingUDPResolver)(nil)

func (r *blockingUDPResolver) LookupIP(ctx context.Context, host string) ([]netip.Addr, error) {
	r.once.Do(func() {
		if r.entered != nil {
			close(r.entered)
		}
	})
	if r.release != nil {
		<-r.release
	}
	return []netip.Addr{netip.MustParseAddr("198.51.100.88")}, nil
}

func (r *blockingUDPResolver) LookupIPv4(ctx context.Context, host string) ([]netip.Addr, error) {
	return r.LookupIP(ctx, host)
}

func (r *blockingUDPResolver) LookupIPv6(ctx context.Context, host string) ([]netip.Addr, error) {
	return nil, resolver.ErrIPNotFound
}

func (r *blockingUDPResolver) ResolveECH(ctx context.Context, host string) ([]byte, error) {
	return nil, errors.New("no ech")
}

func (r *blockingUDPResolver) ExchangeContext(ctx context.Context, m *D.Msg) (*D.Msg, error) {
	return nil, errors.New("not implemented")
}

func (r *blockingUDPResolver) Invalid() bool    { return true }
func (r *blockingUDPResolver) ClearCache()      {}
func (r *blockingUDPResolver) ResetConnection() {}

func newTestMieruWithFakeClient(t *testing.T, targetResolver resolver.Resolver) (*MieruBridge, *fakeMieruLifecycleClient) {
	t.Helper()
	opt := MieruOption{
		BasicOption: BasicOption{
			TargetResolver: targetResolver,
		},
		Name:      "mieru-test",
		Server:    "198.51.100.10",
		Port:      8443,
		Transport: "TCP",
		UDP:       true,
		UserName:  "alice",
		Password:  "secret",
	}
	m, err := NewMieruBridge(MieruBridgeOption{MieruOption: opt})
	if err != nil {
		t.Fatalf("NewMieru: %v", err)
	}
	cfg, err := m.client.Load()
	if err != nil {
		t.Fatalf("client.Load: %v", err)
	}
	fakeClient := newFakeMieruLifecycleClient(cfg)
	m.session.Client = fakeClient
	return m, fakeClient
}

func TestMieruClosePreventsLateUDPResolveFromRestartingClient(t *testing.T) {
	dnsResolver := &blockingUDPResolver{
		entered: make(chan struct{}),
		release: make(chan struct{}),
	}
	m, fakeClient := newTestMieruWithFakeClient(t, dnsResolver)

	// Start the client lazily once via TCP DialContext.
	conn, err := m.DialContext(context.Background(), &C.Metadata{
		NetWork: C.TCP,
		DstIP:   netip.MustParseAddr("198.51.100.1"),
		DstPort: 443,
	})
	if err != nil {
		t.Fatalf("initial DialContext: %v", err)
	}
	_ = conn.Close()
	if !fakeClient.IsRunning() || fakeClient.startCount != 1 {
		t.Fatalf("expected client started once, running=%v startCount=%d", fakeClient.IsRunning(), fakeClient.startCount)
	}

	// Start ListenPacketContext with an unresolved domain so it pauses inside ResolveUDP.
	udpErrCh := make(chan error, 1)
	go func() {
		pc, err := m.ListenPacketContext(context.Background(), &C.Metadata{
			NetWork: C.UDP,
			Host:    "late.example.com",
			DstPort: 53,
		})
		if pc != nil {
			_ = pc.Close()
		}
		udpErrCh <- err
	}()

	<-dnsResolver.entered

	// Close outbound while ListenPacketContext is mid-DNS resolution.
	if err := m.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	if fakeClient.IsRunning() || fakeClient.stopCount != 1 {
		t.Fatalf("expected client stopped once, running=%v stopCount=%d", fakeClient.IsRunning(), fakeClient.stopCount)
	}

	// Unblock DNS resolution; late ensureClientIsRunning MUST fail closed without restarting client.
	close(dnsResolver.release)
	err = <-udpErrCh
	if !errors.Is(err, net.ErrClosed) {
		t.Fatalf("ListenPacketContext after Close = %v, want net.ErrClosed", err)
	}

	fakeClient.mu.Lock()
	defer fakeClient.mu.Unlock()
	if fakeClient.startCount != 1 || fakeClient.startedAfterStop || fakeClient.running {
		t.Fatalf("client restarted after Close: startCount=%d startedAfterStop=%v running=%v",
			fakeClient.startCount, fakeClient.startedAfterStop, fakeClient.running)
	}
}

func TestMieruClosePreventsSubsequentAndConcurrentDialsUnderRace(t *testing.T) {
	t.Run("close before first dial prevents lazy start", func(t *testing.T) {
		m, fakeClient := newTestMieruWithFakeClient(t, &blockingUDPResolver{})
		if err := m.Close(); err != nil {
			t.Fatalf("Close: %v", err)
		}
		if err := m.ensureClientIsRunning(); !errors.Is(err, net.ErrClosed) {
			t.Fatalf("ensureClientIsRunning = %v, want net.ErrClosed", err)
		}
		if _, err := m.DialContext(context.Background(), &C.Metadata{
			NetWork: C.TCP,
			DstIP:   netip.MustParseAddr("198.51.100.2"),
			DstPort: 80,
		}); !errors.Is(err, net.ErrClosed) {
			t.Fatalf("DialContext = %v, want net.ErrClosed", err)
		}
		if _, err := m.ListenPacketContext(context.Background(), &C.Metadata{
			NetWork: C.UDP,
			Host:    "never-resolve.example.com",
			DstPort: 53,
		}); !errors.Is(err, net.ErrClosed) {
			t.Fatalf("ListenPacketContext = %v, want net.ErrClosed", err)
		}
		fakeClient.mu.Lock()
		defer fakeClient.mu.Unlock()
		if fakeClient.startCount != 0 || fakeClient.stopCount != 0 {
			t.Fatalf("unexpected lifecycle calls: start=%d stop=%d", fakeClient.startCount, fakeClient.stopCount)
		}
	})

	t.Run("concurrent dials and close never restart after stop", func(t *testing.T) {
		m, fakeClient := newTestMieruWithFakeClient(t, &blockingUDPResolver{})

		startGate := make(chan struct{})
		var wg sync.WaitGroup
		for i := 0; i < 24; i++ {
			wg.Add(1)
			go func(idx int) {
				defer wg.Done()
				<-startGate
				switch idx % 3 {
				case 0:
					_ = m.ensureClientIsRunning()
				case 1:
					c, err := m.DialContext(context.Background(), &C.Metadata{
						NetWork: C.TCP,
						DstIP:   netip.MustParseAddr("198.51.100.3"),
						DstPort: 443,
					})
					if err == nil && c != nil {
						_ = c.Close()
					}
				case 2:
					pc, err := m.ListenPacketContext(context.Background(), &C.Metadata{
						NetWork: C.UDP,
						Host:    "race.example.com",
						DstPort: 53,
					})
					if err == nil && pc != nil {
						_ = pc.Close()
					}
				}
			}(i)
		}
		for i := 0; i < 4; i++ {
			wg.Add(1)
			go func() {
				defer wg.Done()
				<-startGate
				_ = m.Close()
			}()
		}
		close(startGate)
		wg.Wait()

		fakeClient.mu.Lock()
		startCount := fakeClient.startCount
		stopCount := fakeClient.stopCount
		startedAfterStop := fakeClient.startedAfterStop
		running := fakeClient.running
		fakeClient.mu.Unlock()

		if startCount > 1 {
			t.Fatalf("Start() called %d times, want <= 1", startCount)
		}
		if stopCount > 1 {
			t.Fatalf("Stop() called %d times, want <= 1", stopCount)
		}
		if startedAfterStop || running {
			t.Fatalf("client left running or restarted after stop: startedAfterStop=%v running=%v", startedAfterStop, running)
		}

		if err := m.ensureClientIsRunning(); !errors.Is(err, net.ErrClosed) {
			t.Fatalf("post-Close ensureClientIsRunning = %v, want net.ErrClosed", err)
		}
	})
}

type failedHandshakeClient struct {
	*fakeMieruLifecycleClient
	conn net.Conn
}

func (f *failedHandshakeClient) DialContext(context.Context, net.Addr) (net.Conn, error) {
	return f.conn, context.DeadlineExceeded
}

func TestMieruFailedHandshakeClosesSession(t *testing.T) {
	for _, network := range []C.NetWork{C.TCP, C.UDP} {
		m, fake := newTestMieruWithFakeClient(t, &blockingUDPResolver{})
		left, right := net.Pipe()
		defer left.Close()
		defer right.Close()
		defer m.Close()
		m.session.Client = &failedHandshakeClient{fake, left}
		meta := &C.Metadata{NetWork: network, DstIP: netip.MustParseAddr("192.0.2.1"), DstPort: 443}
		var err error
		if network == C.TCP {
			_, err = m.DialContext(context.Background(), meta)
		} else {
			_, err = m.ListenPacketContext(context.Background(), meta)
		}
		if !errors.Is(err, context.DeadlineExceeded) {
			t.Fatalf("%v handshake: %v", network, err)
		}
		if err := left.SetDeadline(time.Time{}); !errors.Is(err, io.ErrClosedPipe) {
			t.Fatalf("%v session still open: %v", network, err)
		}
	}
}

func TestMieruCancellationReturnsBeforeLateHandshake(t *testing.T) {
	m, fake := newTestMieruWithFakeClient(t, &blockingUDPResolver{})
	started, release := make(chan struct{}), make(chan struct{})
	fake.dialHook = func() { close(started); <-release }
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() {
		_, err := m.DialContext(ctx, &C.Metadata{NetWork: C.TCP, DstIP: netip.MustParseAddr("192.0.2.1"), DstPort: 443})
		done <- err
	}()
	<-started
	cancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Errorf("dial returned %v", err)
		}
	case <-time.After(time.Second):
		t.Error("cancelled request still blocked behind SOCKS response")
	}
	close(release)
	if err := m.Close(); err != nil {
		t.Fatal(err)
	}
}

func TestMieruReadFirstStartsHandshakeAndRestoresDeadline(t *testing.T) {
	left, right := net.Pipe()
	defer left.Close()
	defer right.Close()
	conn := &mieruEarlyConn{Conn: left, request: []byte{1}}
	go func() {
		var b [1]byte
		if _, err := right.Read(b[:]); err == nil && b[0] == 1 {
			_, _ = right.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 80})
		}
	}()
	_ = conn.SetDeadline(time.Now().Add(40 * time.Millisecond))
	done := make(chan error, 1)
	go func() { _, err := conn.Read(make([]byte, 1)); done <- err }()
	select {
	case err := <-done:
		if e, ok := err.(net.Error); !ok || !e.Timeout() {
			t.Fatalf("read: %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("read-first handshake lost deadline")
	}
}

func TestMieruCancelPartialReply(t *testing.T) {
	left, right := net.Pipe()
	defer right.Close()
	defer left.Close()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- exchangeMieruReply(ctx, left, []byte{1}) }()
	_ = right.SetDeadline(time.Now().Add(time.Second))
	if _, err := right.Read(make([]byte, 1)); err != nil {
		t.Fatal(err)
	}
	if _, err := right.Write([]byte{5}); err != nil {
		t.Fatal(err)
	}
	cancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("session read survived cancellation")
	}
}

func TestMieruEarlyDeadlineChangedDuringReply(t *testing.T) {
	left, right := net.Pipe()
	defer right.Close()
	defer left.Close()
	conn := &mieruEarlyConn{Conn: left, request: []byte{1}}
	done := make(chan error, 1)
	go func() { _, err := conn.Write(nil); done <- err }()
	_ = right.SetDeadline(time.Now().Add(time.Second))
	if _, err := right.Read(make([]byte, 1)); err != nil {
		t.Fatal(err)
	}
	_ = conn.SetReadDeadline(time.Now().Add(time.Millisecond * 15))
	select {
	case err := <-done:
		if !errors.Is(err, context.DeadlineExceeded) {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("deadline update did not interrupt handshake")
	}
}

func TestMieruEarlyConnLocalCloseVsDeadlineHandshakeFailure(t *testing.T) {
	// Closing two mieruEarlyConn streams locally before server reply must NOT emit ErrMieruHandshakeFailure
	// nor report handshake failure via the report callback.
	for i := 0; i < 2; i++ {
		left, right := net.Pipe()
		defer right.Close()
		defer left.Close()

		var reportMu sync.Mutex
		var reported []error
		conn := &mieruEarlyConn{
			Conn:    left,
			request: []byte{5, 1, 0, 1, 192, 0, 2, 1, 1, 187},
			report: func(err error) {
				reportMu.Lock()
				reported = append(reported, err)
				reportMu.Unlock()
			},
		}

		reqRead := make(chan struct{})
		go func() {
			buf := make([]byte, 32)
			if _, err := right.Read(buf); err == nil {
				close(reqRead)
			}
		}()

		errCh := make(chan error, 1)
		go func() {
			if i == 0 {
				_, err := conn.Write([]byte("hello"))
				errCh <- err
			} else {
				_, err := conn.Read(make([]byte, 16))
				errCh <- err
			}
		}()

		select {
		case <-reqRead:
		case <-time.After(time.Second):
			t.Fatalf("stream %d: request did not reach server side", i)
		}

		if err := conn.Close(); err != nil {
			t.Fatalf("stream %d: Close: %v", i, err)
		}

		select {
		case err := <-errCh:
			if err == nil {
				t.Fatalf("stream %d: expected error after local Close, got nil", i)
			}
			if errors.Is(err, ErrMieruHandshakeFailure) {
				t.Fatalf("stream %d: local Close must not emit ErrMieruHandshakeFailure, got %v", i, err)
			}
			if !errors.Is(err, net.ErrClosed) {
				t.Fatalf("stream %d: expected net.ErrClosed on local Close, got %v", i, err)
			}
		case <-time.After(time.Second):
			t.Fatalf("stream %d: handshake did not unblock on local Close", i)
		}

		reportMu.Lock()
		for _, repErr := range reported {
			if repErr != nil && errors.Is(repErr, ErrMieruHandshakeFailure) {
				reportMu.Unlock()
				t.Fatalf("stream %d: report received ErrMieruHandshakeFailure on local Close: %v", i, repErr)
			}
		}
		if len(reported) != 0 {
			reportMu.Unlock()
			t.Fatalf("stream %d: expected report skipped on local Close, got %v", i, reported)
		}
		reportMu.Unlock()
	}

	// Conversely, true read-deadline timeout without local Close MUST still wrap ErrMieruHandshakeFailure and report it.
	left, right := net.Pipe()
	defer right.Close()
	defer left.Close()

	var reportedErr error
	var reportCalled bool
	timeoutConn := &mieruEarlyConn{
		Conn:    left,
		request: []byte{5, 1, 0, 1, 192, 0, 2, 1, 1, 187},
		report: func(err error) {
			reportCalled = true
			reportedErr = err
		},
	}

	reqRead := make(chan struct{})
	go func() {
		buf := make([]byte, 32)
		if _, err := right.Read(buf); err == nil {
			close(reqRead)
		}
	}()

	errCh := make(chan error, 1)
	go func() {
		_, err := timeoutConn.Read(make([]byte, 16))
		errCh <- err
	}()

	select {
	case <-reqRead:
	case <-time.After(time.Second):
		t.Fatal("timeout stream: request did not reach server side")
	}

	_ = timeoutConn.SetReadDeadline(time.Now().Add(20 * time.Millisecond))

	select {
	case err := <-errCh:
		if !errors.Is(err, ErrMieruHandshakeFailure) || !errors.Is(err, context.DeadlineExceeded) {
			t.Fatalf("timeout stream: err = %v, want ErrMieruHandshakeFailure + context.DeadlineExceeded", err)
		}
	case <-time.After(time.Second):
		t.Fatal("timeout stream: read deadline did not abort handshake")
	}
	if !reportCalled || !errors.Is(reportedErr, ErrMieruHandshakeFailure) {
		t.Fatalf("timeout stream: reportCalled=%v reportedErr=%v, want ErrMieruHandshakeFailure", reportCalled, reportedErr)
	}
}
