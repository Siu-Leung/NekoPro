package clashapi

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/trafficcontrol"
	"github.com/sagernet/sing-box/common/urltest"
	"github.com/sagernet/sing-box/log"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/ws"
	"github.com/sagernet/ws/wsutil"

	mDNS "github.com/miekg/dns"
)

func TestConnectionsIntervalValidationAndClamping(t *testing.T) {
	validCases := []struct {
		raw  string
		want int
	}{
		{"", defaultConnectionsIntervalMs},
		{"1", minConnectionsIntervalMs},
		{"50", minConnectionsIntervalMs},
		{"200", 200},
		{"1500", 1500},
		{"3600000", maxConnectionsIntervalMs},
		{"9223372036855", maxConnectionsIntervalMs}, // overflows time.Duration*Millisecond if unclamped
		{"9223372036854775807", maxConnectionsIntervalMs},
	}
	for _, tc := range validCases {
		got, err := parseConnectionsIntervalMs(tc.raw)
		if err != nil {
			t.Fatalf("parseConnectionsIntervalMs(%q) err = %v, want %d", tc.raw, err, tc.want)
		}
		if got != tc.want {
			t.Fatalf("parseConnectionsIntervalMs(%q) = %d, want %d", tc.raw, got, tc.want)
		}
	}

	invalidCases := []string{"0", "-1", "-100", "abc", "999999999999999999999999999"}
	for _, raw := range invalidCases {
		if got, err := parseConnectionsIntervalMs(raw); err == nil {
			t.Fatalf("parseConnectionsIntervalMs(%q) = %d, want error", raw, got)
		}
	}

	tm := trafficcontrol.NewManager()
	handler := connectionRouter(context.Background(), nil, tm)

	for _, query := range []string{"?interval=1", "?interval=9223372036855"} {
		rec := httptest.NewRecorder()
		req := httptest.NewRequest(http.MethodGet, "/"+query, nil)
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("GET /%s status = %d, want 200", query, rec.Code)
		}
	}
}

func TestInuseMemoryNonZero(t *testing.T) {
	if mem := inuseMemory(); mem == 0 {
		t.Fatal("inuseMemory() = 0, want > 0")
	}
}

type deadlineTrackingConn struct {
	net.Conn
	mu            sync.Mutex
	writeDeadline time.Time
}

func (c *deadlineTrackingConn) SetWriteDeadline(t time.Time) error {
	c.mu.Lock()
	c.writeDeadline = t
	c.mu.Unlock()
	return c.Conn.SetWriteDeadline(t)
}

func TestWebSocketMonitorFrameLimitAndWriteDeadline(t *testing.T) {
	t.Run("oversized client frame closes connection", func(t *testing.T) {
		serverConn, clientConn := net.Pipe()
		defer clientConn.Close()

		done := monitorWebSocketClient(newWSConnWriter(serverConn))

		oversized := bytes.Repeat([]byte("A"), int(maxWebSocketClientFrameBytes)+64)
		go func() {
			_ = wsutil.WriteClientMessage(clientConn, ws.OpText, oversized)
		}()

		select {
		case <-done:
		case <-time.After(2 * time.Second):
			t.Fatal("monitorWebSocketClient did not close connection on oversized frame")
		}
	})

	t.Run("writeWebSocketServerText sets write deadline", func(t *testing.T) {
		serverConn, clientConn := net.Pipe()
		defer serverConn.Close()
		defer clientConn.Close()

		tracked := &deadlineTrackingConn{Conn: serverConn}
		writer := newWSConnWriter(tracked)
		go func() {
			_, _, _ = wsutil.ReadServerData(clientConn)
		}()

		before := time.Now()
		if err := writeWebSocketServerText(writer, []byte(`{"ok":true}`)); err != nil {
			t.Fatalf("writeWebSocketServerText: %v", err)
		}
		tracked.mu.Lock()
		wd := tracked.writeDeadline
		tracked.mu.Unlock()
		if wd.IsZero() || wd.Before(before.Add(5*time.Second)) {
			t.Fatalf("unexpected write deadline %v (before=%v)", wd, before)
		}
	})

	t.Run("concurrent server text and client ping frames never race or interleave", func(t *testing.T) {
		serverConn, clientConn := net.Pipe()
		defer clientConn.Close()

		tracked := &deadlineTrackingConn{Conn: serverConn}
		writer := newWSConnWriter(tracked)
		done := monitorWebSocketClient(writer)

		const messageCount = 64
		const pingCount = 64
		expectedText := bytes.Repeat([]byte("x"), 256)

		readErrCh := make(chan error, 1)
		var textSeen, pongSeen atomic.Int32
		go func() {
			for textSeen.Load() < messageCount || pongSeen.Load() < pingCount {
				frame, err := ws.ReadFrame(clientConn)
				if err != nil {
					readErrCh <- err
					return
				}
				switch frame.Header.OpCode {
				case ws.OpText:
					if !bytes.Equal(frame.Payload, expectedText) {
						readErrCh <- newError("corrupted text frame")
						return
					}
					textSeen.Add(1)
				case ws.OpPong:
					if string(frame.Payload) != "ping-payload" {
						readErrCh <- newError("corrupted pong frame")
						return
					}
					pongSeen.Add(1)
				default:
					readErrCh <- newError("unexpected opcode")
					return
				}
			}
			readErrCh <- nil
		}()

		var sendWG sync.WaitGroup
		sendWG.Add(2)
		go func() {
			defer sendWG.Done()
			for range messageCount {
				if err := writeWebSocketServerText(writer, expectedText); err != nil {
					t.Errorf("writeWebSocketServerText: %v", err)
					return
				}
			}
		}()
		go func() {
			defer sendWG.Done()
			for range pingCount {
				if err := wsutil.WriteClientMessage(clientConn, ws.OpPing, []byte("ping-payload")); err != nil {
					t.Errorf("WriteClientMessage ping: %v", err)
					return
				}
			}
		}()

		select {
		case err := <-readErrCh:
			if err != nil {
				t.Fatalf("client read error: %v (text=%d, pong=%d)", err, textSeen.Load(), pongSeen.Load())
			}
		case <-time.After(5 * time.Second):
			t.Fatalf("timed out waiting for frames (text=%d, pong=%d)", textSeen.Load(), pongSeen.Load())
		}
		sendWG.Wait()
		_ = clientConn.Close()
		select {
		case <-done:
		case <-time.After(2 * time.Second):
			t.Fatal("monitorWebSocketClient did not exit after client close")
		}
	})
}

type stubClashDNSRouter struct {
	adapter.DNSRouter
	resp     *mDNS.Msg
	gotCtx   context.Context
	exchange func(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error)
}

func (r *stubClashDNSRouter) Exchange(ctx context.Context, message *mDNS.Msg, options adapter.DNSQueryOptions) (*mDNS.Msg, error) {
	r.gotCtx = ctx
	if r.exchange != nil {
		return r.exchange(ctx, message)
	}
	return r.resp, nil
}

func TestDNSQuerySkipsOPTRecordAndPropagatesRequestContext(t *testing.T) {
	resp := new(mDNS.Msg)
	resp.SetQuestion("example.com.", mDNS.TypeA)
	resp.Response = true
	resp.Answer = []mDNS.RR{
		&mDNS.A{
			Hdr: mDNS.RR_Header{Name: "example.com.", Rrtype: mDNS.TypeA, Class: mDNS.ClassINET, Ttl: 60},
			A:   net.ParseIP("93.184.216.34"),
		},
	}
	// EDNS0 OPT record in Extra previously triggered rr.String()[len(header.String()):] out-of-bounds panic.
	resp.SetEdns0(4096, true)

	stub := &stubClashDNSRouter{resp: resp}
	handler := dnsRouter(stub)

	rec := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodGet, "/query?name=example.com&type=A", nil)
	handler.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("status = %d, want 200, body=%s", rec.Code, rec.Body.String())
	}
	var payload map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &payload); err != nil {
		t.Fatalf("unmarshal response: %v", err)
	}
	if _, hasAdditional := payload["Additional"]; hasAdditional {
		t.Fatalf("expected OPT record filtered out of Additional, got %v", payload["Additional"])
	}
	answers, ok := payload["Answer"].([]any)
	if !ok || len(answers) != 1 {
		t.Fatalf("expected 1 Answer, got %#v", payload["Answer"])
	}
	firstAnswer := answers[0].(map[string]any)
	if firstAnswer["data"] != "93.184.216.34" {
		t.Fatalf("Answer[0].data = %v, want 93.184.216.34", firstAnswer["data"])
	}

	// Canceled request context must propagate to router.Exchange.
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	stub.exchange = func(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
		return nil, ctx.Err()
	}
	rec2 := httptest.NewRecorder()
	req2 := httptest.NewRequest(http.MethodGet, "/query?name=example.com&type=A", nil).WithContext(ctx)
	handler.ServeHTTP(rec2, req2)
	if stub.gotCtx.Err() != context.Canceled {
		t.Fatalf("expected canceled request context to propagate, got %v", stub.gotCtx.Err())
	}
}

func TestProxiesNilDefaultAndTimeoutClamping(t *testing.T) {
	t.Run("parseDelayTestTimeout clamping", func(t *testing.T) {
		cases := []struct {
			raw  string
			want time.Duration
		}{
			{"", 5000 * time.Millisecond},
			{"0", 5000 * time.Millisecond},
			{"-10", 5000 * time.Millisecond},
			{"abc", 5000 * time.Millisecond},
			{"1", 100 * time.Millisecond},
			{"99", 100 * time.Millisecond},
			{"100", 100 * time.Millisecond},
			{"2500", 2500 * time.Millisecond},
			{"60000", 60000 * time.Millisecond},
			{"9999999", 60000 * time.Millisecond},
			{"99999999999999999999999999", 60000 * time.Millisecond},
		}
		for _, tc := range cases {
			if got := parseDelayTestTimeout(tc.raw); got != tc.want {
				t.Fatalf("parseDelayTestTimeout(%q) = %v, want %v", tc.raw, got, tc.want)
			}
		}
	})

	t.Run("getProxies handles nil Default outbound without panic", func(t *testing.T) {
		node := newTestDialerOutbound("node-a", nil)
		mgr := newFakeDelayOutboundManager(nil, node)
		srv := &Server{
			ctx:            context.Background(),
			outbound:       mgr,
			urlTestHistory: urltest.NewHistoryStorage(),
			logger:         log.NewNOPFactory().Logger(),
		}
		rec := httptest.NewRecorder()
		req := httptest.NewRequest(http.MethodGet, "/", nil)
		proxyRouter(srv, nil).ServeHTTP(rec, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("status = %d, want 200, body=%s", rec.Code, rec.Body.String())
		}
	})

	t.Run("getProxyDelay propagates request context cancellation", func(t *testing.T) {
		ctx, cancel := context.WithCancel(context.Background())
		cancel()

		var dialCtxErr error
		node := newTestDialerOutbound("node-a", func(dctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
			dialCtxErr = dctx.Err()
			return nil, dctx.Err()
		})
		mgr := newFakeDelayOutboundManager(node, node)
		srv := &Server{
			ctx:            context.Background(),
			outbound:       mgr,
			urlTestHistory: urltest.NewHistoryStorage(),
			logger:         log.NewNOPFactory().Logger(),
		}
		rec := httptest.NewRecorder()
		req := httptest.NewRequest(http.MethodGet, "/node-a/delay?url=https://www.gstatic.com/generate_204&timeout=5000", nil).WithContext(ctx)
		proxyRouter(srv, nil).ServeHTTP(rec, req)
		if rec.Code != http.StatusGatewayTimeout {
			t.Fatalf("status = %d, want 504 (dialCtxErr=%v)", rec.Code, dialCtxErr)
		}
	})
}

func makeZipFiles(t *testing.T, names []string) []*zip.File {
	t.Helper()
	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	for _, name := range names {
		w, err := zw.Create(name)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := w.Write([]byte("x")); err != nil {
			t.Fatal(err)
		}
	}
	if err := zw.Close(); err != nil {
		t.Fatal(err)
	}
	zr, err := zip.NewReader(bytes.NewReader(buf.Bytes()), int64(buf.Len()))
	if err != nil {
		t.Fatal(err)
	}
	return zr.File
}

func TestZipIsInSingleDirectory(t *testing.T) {
	cases := []struct {
		name  string
		files []string
		want  bool
	}{
		{"empty", nil, false},
		{"single root file", []string{"index.html"}, false},
		{"single directory posix", []string{"dist/index.html", "dist/assets/app.js"}, true},
		{"single directory windows backslash", []string{`dist\index.html`, `dist\assets\app.js`}, true},
		{"mixed root file and dir", []string{"dist/index.html", "README.md"}, false},
		{"multiple top directories", []string{"a/index.html", "b/app.js"}, false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			files := makeZipFiles(t, tc.files)
			if got := zipIsInSingleDirectory(files); got != tc.want {
				t.Fatalf("zipIsInSingleDirectory(%v) = %v, want %v", tc.files, got, tc.want)
			}
		})
	}
}
