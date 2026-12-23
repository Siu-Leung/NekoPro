package xhttp

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/metacubex/http"
)

func TestConfigRejectsZeroMinRanges(t *testing.T) {
	badValues := []string{"0", "0-100", "0-1", "-5"}
	for _, v := range badValues {
		cfg := &Config{ScMaxEachPostBytes: v}
		if _, err := cfg.GetNormalizedScMaxEachPostBytes(); err == nil {
			t.Fatalf("GetNormalizedScMaxEachPostBytes(%q) succeeded, want error", v)
		}

		cfg = &Config{ScMaxBufferedPosts: v}
		if _, err := cfg.GetNormalizedScMaxBufferedPosts(); err == nil {
			t.Fatalf("GetNormalizedScMaxBufferedPosts(%q) succeeded, want error", v)
		}

		cfg = &Config{ScMinPostsIntervalMs: v}
		if _, err := cfg.GetNormalizedScMinPostsIntervalMs(); err == nil {
			t.Fatalf("GetNormalizedScMinPostsIntervalMs(%q) succeeded, want error", v)
		}
	}

	goodValues := []string{"", "1", "1-100", "50"}
	for _, v := range goodValues {
		cfg := &Config{
			ScMaxEachPostBytes:   v,
			ScMaxBufferedPosts:   v,
			ScMinPostsIntervalMs: v,
		}
		r1, err := cfg.GetNormalizedScMaxEachPostBytes()
		if err != nil || r1.Min <= 0 {
			t.Fatalf("GetNormalizedScMaxEachPostBytes(%q) = %+v, %v; want Min > 0", v, r1, err)
		}
		r2, err := cfg.GetNormalizedScMaxBufferedPosts()
		if err != nil || r2.Min <= 0 {
			t.Fatalf("GetNormalizedScMaxBufferedPosts(%q) = %+v, %v; want Min > 0", v, r2, err)
		}
		r3, err := cfg.GetNormalizedScMinPostsIntervalMs()
		if err != nil || r3.Min <= 0 {
			t.Fatalf("GetNormalizedScMinPostsIntervalMs(%q) = %+v, %v; want Min > 0", v, r3, err)
		}
	}
}

type countingCloser struct {
	closes atomic.Int32
}

func (c *countingCloser) Read(p []byte) (int, error)  { return 0, io.EOF }
func (c *countingCloser) Write(p []byte) (int, error) { return len(p), nil }
func (c *countingCloser) Close() error {
	c.closes.Add(1)
	return nil
}

func TestConnConcurrentDeadlineAndCloseRaceFree(t *testing.T) {
	w := &countingCloser{}
	r := &countingCloser{}
	var onCloseCalls atomic.Int32

	conn := &Conn{
		writer:  w,
		reader:  r,
		onClose: func() { onCloseCalls.Add(1) },
	}

	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func(id int) {
			defer wg.Done()
			for j := 0; j < 20; j++ {
				if j%3 == 0 {
					_ = conn.SetDeadline(time.Time{})
				} else {
					_ = conn.SetReadDeadline(time.Now().Add(time.Duration(10+id) * time.Millisecond))
					_ = conn.SetWriteDeadline(time.Now().Add(time.Duration(20+id) * time.Millisecond))
				}
			}
		}(i)
	}
	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			time.Sleep(5 * time.Millisecond)
			_ = conn.Close()
		}()
	}
	wg.Wait()

	// Ensure Close is idempotent and stops/nils any timer.
	if err := conn.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	if w.closes.Load() != 1 || r.closes.Load() != 1 || onCloseCalls.Load() != 1 {
		t.Fatalf("expected exactly 1 close each, got writer=%d reader=%d onClose=%d",
			w.closes.Load(), r.closes.Load(), onCloseCalls.Load())
	}

	// Setting a deadline after Close must not arm a leaked timer.
	_ = conn.SetDeadline(time.Now().Add(time.Hour))
	conn.deadlineMu.Lock()
	timerAfterClose := conn.deadline
	conn.deadlineMu.Unlock()
	if timerAfterClose != nil {
		t.Fatal("expected deadline timer to remain nil after Close")
	}
}

func TestNewClientDecouplesDownloadReuseManager(t *testing.T) {
	t.Run("download reuse configured without upload reuse", func(t *testing.T) {
		var uploadCreated, downloadCreated atomic.Int64
		cfg := &Config{
			Mode: "stream-up",
			Host: "example.com",
			DownloadConfig: &Config{
				Host: "dl.example.com",
				ReuseConfig: &ReuseConfig{
					MaxConcurrency:   "2",
					MaxConnections:   "1",
					HMaxRequestTimes: "10",
				},
			},
		}
		client, err := NewClient(
			cfg,
			makeTestTransportFactory(&uploadCreated),
			makeTestTransportFactory(&downloadCreated),
			false,
		)
		if err != nil {
			t.Fatalf("NewClient: %v", err)
		}
		defer client.Close()

		if client.uploadManager != nil {
			t.Fatal("expected uploadManager to be nil")
		}
		if client.downloadManager == nil {
			t.Fatal("expected downloadManager to be initialized independently")
		}

		_, dl1, err := client.getTransport()
		if err != nil {
			t.Fatalf("getTransport 1: %v", err)
		}
		rt1, ok := dl1.(*ReuseTransport)
		if !ok {
			t.Fatalf("expected *ReuseTransport for download, got %T", dl1)
		}
		id1 := transportID(rt1)
		_ = rt1.Close()

		_, dl2, err := client.getTransport()
		if err != nil {
			t.Fatalf("getTransport 2: %v", err)
		}
		rt2 := dl2.(*ReuseTransport)
		if id2 := transportID(rt2); id2 != id1 {
			t.Fatalf("expected download transport reuse: got %d and %d", id1, id2)
		}
		_ = rt2.Close()
	})

	t.Run("upload reuse configured with download config without download reuse", func(t *testing.T) {
		var uploadCreated, downloadCreated atomic.Int64
		cfg := &Config{
			Mode: "stream-up",
			Host: "example.com",
			ReuseConfig: &ReuseConfig{
				MaxConcurrency:   "2",
				MaxConnections:   "1",
				HMaxRequestTimes: "10",
			},
			DownloadConfig: &Config{
				Host: "dl.example.com",
			},
		}
		client, err := NewClient(
			cfg,
			makeTestTransportFactory(&uploadCreated),
			makeTestTransportFactory(&downloadCreated),
			false,
		)
		if err != nil {
			t.Fatalf("NewClient: %v", err)
		}
		defer client.Close()

		if client.uploadManager == nil {
			t.Fatal("expected uploadManager to be initialized")
		}
		if client.downloadManager != nil {
			t.Fatal("expected downloadManager to remain nil when DownloadConfig.ReuseConfig is nil")
		}
		ul, dl, err := client.getTransport()
		if err != nil {
			t.Fatalf("getTransport: %v", err)
		}
		if ul == nil || dl == nil {
			t.Fatal("expected non-nil upload and download transports")
		}
		_ = ul.(*ReuseTransport).Close()
	})
}

func TestReuseManagerGetTransportAfterClose(t *testing.T) {
	var created atomic.Int64
	manager, err := NewReuseManager(&ReuseConfig{
		MaxConcurrency:   "1",
		MaxConnections:   "1",
		HMaxRequestTimes: "10",
	}, makeTestTransportFactory(&created))
	if err != nil {
		t.Fatal(err)
	}

	rt := manager.GetTransport().(*ReuseTransport)
	_ = rt.Close()
	if err := manager.Close(); err != nil {
		t.Fatal(err)
	}
	before := created.Load()
	if got := manager.GetTransport(); got != nil {
		t.Fatalf("expected nil transport after ReuseManager.Close, got %T", got)
	}
	if created.Load() != before {
		t.Fatalf("expected maker not to be called after Close: before=%d after=%d", before, created.Load())
	}

	// Client.Dial after Client.Close returns net.ErrClosed cleanly.
	var cCreated atomic.Int64
	client, err := NewClient(&Config{
		Mode: "stream-one",
		Host: "example.com",
		ReuseConfig: &ReuseConfig{
			MaxConcurrency:   "1",
			MaxConnections:   "1",
			HMaxRequestTimes: "10",
		},
	}, makeTestTransportFactory(&cCreated), nil, false)
	if err != nil {
		t.Fatal(err)
	}
	_ = client.Close()
	if _, err := client.Dial(context.Background()); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("Dial after Close err = %v, want net.ErrClosed", err)
	}
}

type funcRoundTripper func(*http.Request) (*http.Response, error)

func (f funcRoundTripper) RoundTrip(req *http.Request) (*http.Response, error) {
	return f(req)
}

func TestDialPacketUpErrorPathsReturnCleanly(t *testing.T) {
	wantErr := errors.New("dial failed")
	client, err := NewClient(&Config{
		Mode: "packet-up",
		Host: "example.com",
	}, func() http.RoundTripper {
		return funcRoundTripper(func(req *http.Request) (*http.Response, error) {
			return nil, wantErr
		})
	}, nil, false)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()

	if _, err := client.DialPacketUp(context.Background()); !errors.Is(err, wantErr) {
		t.Fatalf("DialPacketUp err = %v, want %v", err, wantErr)
	}
}

func TestPacketUpWriterCloseUnblocksBlockedWrite(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	rt := funcRoundTripper(func(req *http.Request) (*http.Response, error) {
		return &http.Response{
			StatusCode: http.StatusOK,
			Body:       io.NopCloser(bytes.NewReader(nil)),
			Header:     make(http.Header),
		}, nil
	})

	w := &PacketUpWriter{
		ctx:                  ctx,
		cancel:               cancel,
		cfg:                  &Config{Host: "example.com"},
		scMaxEachPostBytes:   4,
		scMinPostsIntervalMs: Range{Min: 60000, Max: 60000},
		sessionID:            "sess-1",
		transport:            rt,
	}
	w.writeCond = sync.Cond{L: &w.writeMu}

	writeDone := make(chan error, 1)
	go func() {
		// 12 bytes exceeds scMaxEachPostBytes (4), so Write blocks in writeCond.Wait().
		_, err := w.Write([]byte("123456789012"))
		writeDone <- err
	}()

	// Wait briefly for Write to fill buffer and enter Wait().
	time.Sleep(30 * time.Millisecond)

	if err := w.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}

	select {
	case err := <-writeDone:
		if !errors.Is(err, net.ErrClosed) {
			t.Fatalf("blocked Write returned %v, want net.ErrClosed", err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for blocked Write to unblock after Close")
	}

	// Subsequent Write must also fail immediately with net.ErrClosed.
	if _, err := w.Write([]byte("x")); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("post-Close Write returned %v, want net.ErrClosed", err)
	}
}

func TestRC3PacketUpWriterCloseIsAtomicAgainstLateWrites(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	enterRT := make(chan struct{})
	releaseRT := make(chan struct{})
	rt := funcRoundTripper(func(req *http.Request) (*http.Response, error) {
		select {
		case enterRT <- struct{}{}:
		default:
		}
		select {
		case <-releaseRT:
		case <-time.After(2 * time.Second):
		}
		return &http.Response{
			StatusCode: http.StatusOK,
			Body:       io.NopCloser(bytes.NewReader(nil)),
			Header:     make(http.Header),
		}, nil
	})

	w := &PacketUpWriter{
		ctx:                  ctx,
		cancel:               cancel,
		cfg:                  &Config{Host: "example.com"},
		scMaxEachPostBytes:   4,
		scMinPostsIntervalMs: Range{Min: 60000, Max: 60000},
		sessionID:            "sess-rc3",
		transport:            rt,
	}
	w.writeCond = sync.Cond{L: &w.writeMu}

	// Trigger timer-driven flush that blocks inside RoundTrip (in background since full buffer blocks Write).
	go func() { _, _ = w.Write([]byte("1234")) }()
	time.Sleep(20 * time.Millisecond)
	w.writeMu.Lock()
	if w.timer != nil {
		w.timer.Stop()
		w.timer = nil
	}
	w.writeMu.Unlock()
	go w.flush()

	select {
	case <-enterRT:
	case <-time.After(time.Second):
		t.Fatal("flush did not reach RoundTrip")
	}

	// While RoundTrip is blocked in network I/O, Write() and Close() must not be blocked
	// on writeMu (proving we no longer hold writeMu across network I/O).
	closeDone := make(chan error, 1)
	go func() { closeDone <- w.Close() }()
	close(releaseRT)
	select {
	case <-closeDone:
	case <-time.After(1500 * time.Millisecond):
		t.Fatal("Close timed out unexpectedly")
	}
	if _, err := w.Write([]byte("late")); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("post-Close Write err = %v, want net.ErrClosed", err)
	}
}
