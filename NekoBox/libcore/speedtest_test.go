package libcore

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	box "github.com/sagernet/sing-box"
)

type speedTestRequestLog struct {
	access  sync.Mutex
	methods map[string]map[string]int
}

func newSpeedTestRequestLog() *speedTestRequestLog {
	return &speedTestRequestLog{methods: make(map[string]map[string]int)}
}

func (l *speedTestRequestLog) record(request *http.Request) {
	l.access.Lock()
	defer l.access.Unlock()
	if l.methods[request.URL.Path] == nil {
		l.methods[request.URL.Path] = make(map[string]int)
	}
	l.methods[request.URL.Path][request.Method]++
}

func (l *speedTestRequestLog) count(path string, method string) int {
	l.access.Lock()
	defer l.access.Unlock()
	return l.methods[path][method]
}

type speedTestFixture struct {
	server   *httptest.Server
	requests *speedTestRequestLog
	dials    atomic.Int64
}

func newSpeedTestFixture(t *testing.T) *speedTestFixture {
	t.Helper()
	requestLog := newSpeedTestRequestLog()
	var serverURL string
	server := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
		requestLog.record(request)
		switch request.URL.Path {
		case "/servers-primary":
			writer.WriteHeader(http.StatusOK)
		case "/servers-fallback":
			writer.Header().Set("Content-Type", "application/xml")
			_, _ = fmt.Fprintf(writer, `<?xml version="1.0"?><settings><servers><server url="%s/speedtest/upload.php" lat="0" lon="0" name="Fixture" country="Testland" sponsor="Throne" id="42" host="fixture.invalid" /></servers></settings>`, serverURL)
		case "/speedtest/latency.txt":
			_, _ = writer.Write([]byte("test=test"))
		case "/speedtest/random1000x1000.jpg", "/simple.bin":
			_, _ = writer.Write([]byte(strings.Repeat("d", 4096)))
		case "/speedtest/upload.php":
			_, _ = io.Copy(io.Discard, request.Body)
			writer.WriteHeader(http.StatusOK)
			_, _ = writer.Write([]byte("ok"))
		default:
			http.NotFound(writer, request)
		}
	}))
	serverURL = server.URL
	t.Cleanup(server.Close)
	return &speedTestFixture{
		server:   server,
		requests: requestLog,
	}
}

func (f *speedTestFixture) dialer(ctx context.Context, network string, address string) (net.Conn, error) {
	f.dials.Add(1)
	return (&net.Dialer{}).DialContext(ctx, network, address)
}

func (f *speedTestFixture) config(t *testing.T, mode string) speedTestConfig {
	t.Helper()
	config, err := newSpeedTestConfig(
		mode,
		500, // Allow local discovery and fallback under race instrumentation.
		f.server.URL+"/servers-primary",
		f.server.URL+"/servers-fallback",
		f.server.URL+"/simple.bin",
	)
	if err != nil {
		t.Fatal(err)
	}
	config.connections = 2
	config.uploadPayloadBytes = 1024
	return config
}

func TestDeriveSpeedTestURLs(t *testing.T) {
	latencyURL, err := deriveSpeedTestLatencyURL("https://example.com/speedtest/upload.php?ignored=false")
	if err != nil {
		t.Fatal(err)
	}
	if latencyURL != "https://example.com/speedtest/latency.txt?ignored=false" {
		t.Fatalf("unexpected latency URL: %s", latencyURL)
	}

	downloadURL, err := deriveSpeedTestDownloadURL("https://example.com/speedtest/upload.php", 1000)
	if err != nil {
		t.Fatal(err)
	}
	if downloadURL != "https://example.com/speedtest/random1000x1000.jpg" {
		t.Fatalf("unexpected download URL: %s", downloadURL)
	}
}

func TestExecuteSpeedTestModesAndOutboundDialer(t *testing.T) {
	testCases := []struct {
		name            string
		mode            string
		expectDiscovery bool
		expectDownload  bool
		expectUpload    bool
		expectSimple    bool
	}{
		{name: "download and upload", mode: SpeedTestModeDownloadUpload, expectDiscovery: true, expectDownload: true, expectUpload: true},
		{name: "download only", mode: SpeedTestModeDownload, expectDiscovery: true, expectDownload: true},
		{name: "upload only", mode: SpeedTestModeUpload, expectDiscovery: true, expectUpload: true},
		{name: "simple download", mode: SpeedTestModeSimpleDownload, expectSimple: true},
	}

	for _, testCase := range testCases {
		t.Run(testCase.name, func(t *testing.T) {
			fixture := newSpeedTestFixture(t)
			var samples atomic.Int64
			outcome, err := executeSpeedTest(
				context.Background(),
				fixture.config(t, testCase.mode),
				fixture.dialer,
				func(speedTestProgress) { samples.Add(1) },
			)
			if err != nil {
				t.Fatal(err)
			}
			if fixture.dials.Load() == 0 {
				t.Fatal("expected every HTTP connection to use the injected outbound dialer")
			}
			if samples.Load() == 0 {
				t.Fatal("expected at least one progress sample")
			}

			assertSpeedTestRequest(t, fixture.requests, "/servers-primary", http.MethodGet, testCase.expectDiscovery)
			assertSpeedTestRequest(t, fixture.requests, "/servers-fallback", http.MethodGet, testCase.expectDiscovery)
			assertSpeedTestRequest(t, fixture.requests, "/speedtest/random1000x1000.jpg", http.MethodGet, testCase.expectDownload)
			assertSpeedTestRequest(t, fixture.requests, "/speedtest/upload.php", http.MethodPost, testCase.expectUpload)
			assertSpeedTestRequest(t, fixture.requests, "/simple.bin", http.MethodGet, testCase.expectSimple)

			if testCase.expectDownload || testCase.expectSimple {
				if outcome.downloadBytes == 0 || outcome.downloadBitsPerSecond == 0 {
					t.Fatalf("expected download measurements, got bytes=%d rate=%d", outcome.downloadBytes, outcome.downloadBitsPerSecond)
				}
			} else if outcome.downloadBytes != 0 || outcome.downloadBitsPerSecond != 0 {
				t.Fatalf("download phase was not trimmed: %+v", outcome)
			}
			if testCase.expectUpload {
				if outcome.uploadBytes == 0 || outcome.uploadBitsPerSecond == 0 {
					t.Fatalf("expected upload measurements, got bytes=%d rate=%d", outcome.uploadBytes, outcome.uploadBitsPerSecond)
				}
			} else if outcome.uploadBytes != 0 || outcome.uploadBitsPerSecond != 0 {
				t.Fatalf("upload phase was not trimmed: %+v", outcome)
			}
			if testCase.expectDiscovery {
				if outcome.server == nil || outcome.server.ID != "42" || outcome.latencyMs < 0 {
					t.Fatalf("unexpected selected server: %+v", outcome)
				}
			} else if outcome.server != nil {
				t.Fatalf("simple download must not discover a server: %+v", outcome.server)
			}
		})
	}
}

func assertSpeedTestRequest(t *testing.T, log *speedTestRequestLog, path string, method string, expected bool) {
	t.Helper()
	count := log.count(path, method)
	if expected && count == 0 {
		t.Fatalf("expected %s %s", method, path)
	}
	if !expected && count != 0 {
		t.Fatalf("did not expect %s %s, got %d request(s)", method, path, count)
	}
}

func TestSimpleDownloadCountsActualBytes(t *testing.T) {
	const payload = "actual response bytes"
	server := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
		_, _ = writer.Write([]byte(payload))
	}))
	defer server.Close()

	client := server.Client()
	var final speedTestProgress
	rate, transferred, err := runSimpleDownload(
		context.Background(),
		client,
		server.URL,
		time.Second,
		func(progress speedTestProgress) { final = progress },
	)
	if err != nil {
		t.Fatal(err)
	}
	if transferred != int64(len(payload)) || final.downloadBytes != int64(len(payload)) {
		t.Fatalf("expected %d actual bytes, got result=%d sample=%d", len(payload), transferred, final.downloadBytes)
	}
	if rate <= 0 || final.downloadBitsPerSecond <= 0 {
		t.Fatalf("expected positive rate, got result=%d sample=%d", rate, final.downloadBitsPerSecond)
	}
}

func TestSimpleDownloadTimeoutAndCancellation(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
		writer.WriteHeader(http.StatusOK)
		if flusher, ok := writer.(http.Flusher); ok {
			flusher.Flush()
		}
		<-request.Context().Done()
	}))
	defer server.Close()

	t.Run("timeout", func(t *testing.T) {
		_, _, err := runSimpleDownload(context.Background(), server.Client(), server.URL, 20*time.Millisecond, func(speedTestProgress) {})
		if !errors.Is(err, context.DeadlineExceeded) {
			t.Fatalf("expected deadline exceeded, got %v", err)
		}
	})

	t.Run("cancel", func(t *testing.T) {
		ctx, cancel := context.WithCancel(context.Background())
		time.AfterFunc(20*time.Millisecond, cancel)
		_, _, err := runSimpleDownload(ctx, server.Client(), server.URL, time.Second, func(speedTestProgress) {})
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("expected cancellation, got %v", err)
		}
	})
}

func TestSimpleDownloadResultErrorDistinguishesContextFromTransport(t *testing.T) {
	closed := errors.New("transport closed")
	tests := []struct {
		name                                string
		callerErr, downloadErr, transferErr error
		bytes                               int64
		want                                error
	}{
		{"timeout with closed transport", nil, context.DeadlineExceeded, closed, 0, context.DeadlineExceeded},
		{"partial timeout is a sample", nil, context.DeadlineExceeded, closed, 10, nil},
		{"caller cancellation with a partial sample", context.Canceled, context.Canceled, closed, 10, context.Canceled},
		{"caller timeout is not a partial sample", context.DeadlineExceeded, context.DeadlineExceeded, closed, 10, context.DeadlineExceeded},
		{"unrelated transport error is retained", nil, nil, closed, 10, closed},
		{"complete", nil, nil, nil, 10, nil},
	}
	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			got := simpleDownloadResultError(tc.callerErr, tc.downloadErr, tc.transferErr, tc.bytes)
			if !errors.Is(got, tc.want) {
				t.Fatalf("want %v, got %v", tc.want, got)
			}
		})
	}
}

func TestTransferPhaseStopsAtConfiguredTimeout(t *testing.T) {
	started := time.Now()
	rate, transferred, err := runTransferPhase(
		context.Background(),
		&http.Client{},
		SpeedTestStageDownload,
		30*time.Millisecond,
		2,
		func(ctx context.Context, _ int, total *atomic.Int64, _ *atomic.Int64) error {
			total.Add(128)
			select {
			case <-ctx.Done():
				return ctx.Err()
			case <-time.After(time.Millisecond):
				return nil
			}
		},
		func(int64, int64) {},
	)
	if err != nil {
		t.Fatal(err)
	}
	if elapsed := time.Since(started); elapsed < 20*time.Millisecond || elapsed > time.Second {
		t.Fatalf("transfer phase ignored configured timeout: %s", elapsed)
	}
	if rate <= 0 || transferred <= 0 {
		t.Fatalf("expected measured transfer, got rate=%d bytes=%d", rate, transferred)
	}
}

func TestSpeedTestSessionCancellationResult(t *testing.T) {
	session := &SpeedTestSession{
		result: SpeedTestResult{Stage: SpeedTestStageDownload},
		done:   make(chan struct{}),
	}
	session.finish(&speedTestOutcome{downloadBytes: 128}, context.Canceled)

	result := session.GetResult()
	if !result.Done || !result.Cancelled || result.Stage != SpeedTestStageCancelled {
		t.Fatalf("unexpected cancellation result: %+v", result)
	}
	if result.DownloadBytes != 128 || result.Error != "" {
		t.Fatalf("cancellation must preserve measurements without reporting success/error: %+v", result)
	}
}

func TestSpeedTestHTTPErrorPropagation(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
		http.Error(writer, "unavailable", http.StatusServiceUnavailable)
	}))
	defer server.Close()

	config, err := newSpeedTestConfig(
		SpeedTestModeSimpleDownload,
		100,
		"",
		"",
		server.URL,
	)
	if err != nil {
		t.Fatal(err)
	}
	_, err = executeSpeedTest(context.Background(), config, (&net.Dialer{}).DialContext, func(speedTestProgress) {})
	if err == nil || !strings.Contains(err.Error(), "503 Service Unavailable") {
		t.Fatalf("expected HTTP status error, got %v", err)
	}
}

func TestDownloadPhaseHTTPErrorPropagation(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
		http.Error(writer, "unavailable", http.StatusServiceUnavailable)
	}))
	defer server.Close()

	var transferred atomic.Int64
	err := downloadSpeedTestPayload(context.Background(), server.Client(), server.URL, &transferred)
	if err == nil || !strings.Contains(err.Error(), "503 Service Unavailable") {
		t.Fatalf("expected download HTTP status error, got %v", err)
	}
	if transferred.Load() != 0 {
		t.Fatalf("failed response must not count as downloaded payload, got %d bytes", transferred.Load())
	}
}

func TestNewSpeedTestConfigDefaultsAndValidation(t *testing.T) {
	config, err := newSpeedTestConfig("", 0, "", "", "")
	if err != nil {
		t.Fatal(err)
	}
	if config.mode != SpeedTestModeDownloadUpload ||
		config.timeout != time.Duration(DefaultSpeedTestTimeoutMs)*time.Millisecond ||
		config.connections != DefaultSpeedTestConnections ||
		config.serverListURL != DefaultSpeedTestServerListURL ||
		config.fallbackServerListURL != FallbackSpeedTestServerListURL ||
		config.simpleDownloadURL != DefaultSimpleDownloadURL {
		t.Fatalf("unexpected defaults: %+v", config)
	}

	if _, err := newSpeedTestConfig("invalid", 100, "", "", ""); err == nil {
		t.Fatal("expected invalid mode to be rejected")
	}
	if _, err := newSpeedTestConfig(SpeedTestModeSimpleDownload, 100, "", "", "file:///tmp/test"); err == nil {
		t.Fatal("expected non-HTTP simple download URL to be rejected")
	}
}

func TestIsBenignTransferError(t *testing.T) {
	if !isBenignTransferError(nil) ||
		!isBenignTransferError(context.Canceled) || !isBenignTransferError(context.DeadlineExceeded) {
		t.Fatal("expected nil/canceled/deadline to be benign")
	}
	if isBenignTransferError(io.EOF) {
		t.Fatal("expected io.EOF not to be masked as benign")
	}
	if isBenignTransferError(io.ErrUnexpectedEOF) {
		t.Fatal("expected io.ErrUnexpectedEOF not to be masked as benign")
	}
	if isBenignTransferError(errors.New("unexpected EOF from proxy")) {
		t.Fatal("expected arbitrary EOF error string not to be masked as benign")
	}
}

func TestSimpleDownloadSamplesLatencyWhileTransferring(t *testing.T) {
	headProbes := make(chan struct{}, 2)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		if req.Method == http.MethodHead {
			select {
			case headProbes <- struct{}{}:
			default:
			}
			w.WriteHeader(http.StatusOK)
			return
		}
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, "start")
		w.(http.Flusher).Flush()
		for probe := 0; probe < 2; probe++ {
			select {
			case <-headProbes:
			case <-req.Context().Done():
				return
			}
		}
		_, _ = io.WriteString(w, "finish")
	}))
	defer server.Close()

	config, err := newSpeedTestConfig(SpeedTestModeSimpleDownload, 5000, "", "", server.URL)
	if err != nil {
		t.Fatal(err)
	}
	config.measureLoadedLatency = true
	outcome, err := executeSpeedTest(context.Background(), config, (&net.Dialer{}).DialContext, func(speedTestProgress) {})
	if err != nil {
		t.Fatal(err)
	}
	if outcome.downloadBytes != int64(len("startfinish")) || outcome.downloadLatencyMs <= 0 {
		t.Fatalf("download bytes and latency under load were not reported: %+v", outcome)
	}
}

func TestUploadSpeedTestRejectsEOFAndStallWithoutHTTPResponse(t *testing.T) {
	t.Run("peer reads 64 bytes then closes without HTTP response (EOF)", func(t *testing.T) {
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer ln.Close()

		go func() {
			for {
				conn, acceptErr := ln.Accept()
				if acceptErr != nil {
					return
				}
				go func(c net.Conn) {
					defer c.Close()
					// Read HTTP headers plus 64 bytes of upload body, then hang up without replying.
					buf := make([]byte, 4096)
					headerEnd := -1
					var received []byte
					for headerEnd < 0 {
						n, readErr := c.Read(buf)
						if n > 0 {
							received = append(received, buf[:n]...)
							if idx := strings.Index(string(received), "\r\n\r\n"); idx >= 0 {
								headerEnd = idx + 4
								break
							}
						}
						if readErr != nil {
							return
						}
					}
					bodyRead := len(received) - headerEnd
					for bodyRead < 64 {
						n, readErr := c.Read(buf[:64-bodyRead])
						bodyRead += n
						if readErr != nil {
							return
						}
					}
				}(conn)
			}
		}()

		client := &http.Client{
			Transport: &http.Transport{
				DisableKeepAlives: true,
			},
		}
		defer client.CloseIdleConnections()
		uploadURL := "http://" + ln.Addr().String() + "/speedtest/upload.php"

		var progressCalled atomic.Int64
		rate, transferred, err := runTransferPhase(
			context.Background(),
			client,
			SpeedTestStageUpload,
			400*time.Millisecond,
			2,
			func(requestCtx context.Context, attempt int, total *atomic.Int64, completed *atomic.Int64) error {
				return uploadSpeedTestPayload(requestCtx, client, uploadURL, uploadChunkBytesForAttempt(attempt, 256<<10), total, completed)
			},
			func(rate int64, total int64) {
				if rate > 0 || total > 0 {
					progressCalled.Add(1)
				}
			},
		)
		if err == nil {
			t.Fatalf("expected upload error when peer closes without HTTP response, got rate=%d bytes=%d", rate, transferred)
		}
		if rate != 0 || transferred != 0 {
			t.Fatalf("failed unacknowledged upload must report zero rate/bytes, got rate=%d bytes=%d", rate, transferred)
		}
		if progressCalled.Load() != 0 {
			t.Fatalf("unacknowledged upload must not emit positive progress samples, got %d", progressCalled.Load())
		}
	})

	t.Run("peer reads 64 bytes then stalls until deadline with no HTTP response", func(t *testing.T) {
		release := make(chan struct{})
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			buf := make([]byte, 64)
			_, _ = io.ReadFull(r.Body, buf)
			select {
			case <-r.Context().Done():
			case <-release:
			}
		}))
		defer server.Close()
		defer close(release)

		client := server.Client()
		var progressCalled atomic.Int64
		rate, transferred, err := runTransferPhase(
			context.Background(),
			client,
			SpeedTestStageUpload,
			150*time.Millisecond,
			2,
			func(requestCtx context.Context, attempt int, total *atomic.Int64, completed *atomic.Int64) error {
				return uploadSpeedTestPayload(requestCtx, client, server.URL, uploadChunkBytesForAttempt(attempt, 256<<10), total, completed)
			},
			func(rate int64, total int64) {
				if rate > 0 || total > 0 {
					progressCalled.Add(1)
				}
			},
		)
		if err == nil || !strings.Contains(err.Error(), "no HTTP response") {
			t.Fatalf("expected 'no HTTP response' error on stalled upload peer, got rate=%d bytes=%d err=%v", rate, transferred, err)
		}
		if rate != 0 || transferred != 0 {
			t.Fatalf("stalled unacknowledged upload must report zero rate/bytes, got rate=%d bytes=%d", rate, transferred)
		}
		if progressCalled.Load() != 0 {
			t.Fatalf("stalled unacknowledged upload must not emit positive progress samples, got %d", progressCalled.Load())
		}
	})

	t.Run("peer returns non-2xx after reading body", func(t *testing.T) {
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			_, _ = io.Copy(io.Discard, r.Body)
			http.Error(w, "service unavailable", http.StatusServiceUnavailable)
		}))
		defer server.Close()

		client := server.Client()
		rate, transferred, err := runTransferPhase(
			context.Background(),
			client,
			SpeedTestStageUpload,
			300*time.Millisecond,
			2,
			func(requestCtx context.Context, attempt int, total *atomic.Int64, completed *atomic.Int64) error {
				return uploadSpeedTestPayload(requestCtx, client, server.URL, uploadChunkBytesForAttempt(attempt, 16<<10), total, completed)
			},
			func(int64, int64) {},
		)
		if err == nil || !strings.Contains(err.Error(), "503 Service Unavailable") {
			t.Fatalf("expected 503 error on non-2xx upload response, got rate=%d bytes=%d err=%v", rate, transferred, err)
		}
		if rate != 0 || transferred != 0 {
			t.Fatalf("non-2xx upload must report zero rate/bytes, got rate=%d bytes=%d", rate, transferred)
		}
	})

	t.Run("peer returns 200 OK after reading upload body and ramps chunk size", func(t *testing.T) {
		var mu sync.Mutex
		var observedLengths []int64
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			n, _ := io.Copy(io.Discard, r.Body)
			mu.Lock()
			observedLengths = append(observedLengths, n)
			mu.Unlock()
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte("ok"))
		}))
		defer server.Close()

		if speedTestUploadInitialChunkBytes != 64<<10 {
			t.Fatalf("speedTestUploadInitialChunkBytes = %d, want %d", speedTestUploadInitialChunkBytes, 64<<10)
		}
		if speedTestUploadMediumChunkBytes != 256<<10 {
			t.Fatalf("speedTestUploadMediumChunkBytes = %d, want %d", speedTestUploadMediumChunkBytes, 256<<10)
		}
		const configuredMax = int64(2 << 20) // 2 MiB
		if got := uploadChunkBytesForAttempt(0, configuredMax); got != speedTestUploadInitialChunkBytes {
			t.Fatalf("attempt 0 chunk = %d, want %d", got, speedTestUploadInitialChunkBytes)
		}
		if got := uploadChunkBytesForAttempt(1, configuredMax); got != speedTestUploadMediumChunkBytes {
			t.Fatalf("attempt 1 chunk = %d, want %d", got, speedTestUploadMediumChunkBytes)
		}
		if got := uploadChunkBytesForAttempt(2, configuredMax); got != configuredMax {
			t.Fatalf("attempt 2 chunk = %d, want %d", got, configuredMax)
		}
		if got := uploadChunkBytesForAttempt(0, 1024); got != 1024 {
			t.Fatalf("attempt 0 chunk with small cap = %d, want 1024", got)
		}

		client := server.Client()
		rate, transferred, err := runTransferPhase(
			context.Background(),
			client,
			SpeedTestStageUpload,
			250*time.Millisecond,
			1,
			func(requestCtx context.Context, attempt int, total *atomic.Int64, completed *atomic.Int64) error {
				return uploadSpeedTestPayload(requestCtx, client, server.URL, uploadChunkBytesForAttempt(attempt, configuredMax), total, completed)
			},
			func(int64, int64) {},
		)
		if err != nil {
			t.Fatalf("expected 200 OK upload to succeed, got %v", err)
		}
		if rate <= 0 || transferred <= 0 {
			t.Fatalf("expected positive upload rate and bytes, got rate=%d bytes=%d", rate, transferred)
		}

		mu.Lock()
		lengths := append([]int64(nil), observedLengths...)
		mu.Unlock()
		if len(lengths) == 0 || lengths[0] != speedTestUploadInitialChunkBytes {
			t.Fatalf("expected first upload payload to start at %d bytes, observed=%v", speedTestUploadInitialChunkBytes, lengths)
		}
		if len(lengths) >= 2 && lengths[1] != speedTestUploadMediumChunkBytes {
			t.Fatalf("expected second upload payload to ramp to %d bytes, observed=%v", speedTestUploadMediumChunkBytes, lengths)
		}
		if len(lengths) >= 3 && lengths[2] != configuredMax {
			t.Fatalf("expected third upload payload to ramp to %d bytes, observed=%v", configuredMax, lengths)
		}
	})
}

func TestSpeedTestSessionCloseWaitsForFullTeardownAndPropagatesError(t *testing.T) {
	t.Run("concurrent Close waits for run and box.Close before returning error", func(t *testing.T) {
		wantErr := errors.New("simulated speedtest box close error")
		runEntered := make(chan struct{})
		closeEntered := make(chan struct{})
		releaseClose := make(chan struct{})
		var boxCloseCalls atomic.Int32

		ctx, cancel := context.WithCancel(context.Background())
		session := &SpeedTestSession{
			box: &BoxInstance{
				closeRawBox: func(*box.Box) error {
					boxCloseCalls.Add(1)
					close(closeEntered)
					<-releaseClose
					return wantErr
				},
			},
			result: SpeedTestResult{
				ProfileKey: "teardown-node",
				Mode:       SpeedTestModeUpload,
				Stage:      SpeedTestStageUpload,
			},
			ctx:     ctx,
			cancel:  cancel,
			done:    make(chan struct{}),
			started: true,
			runOverride: func() (*speedTestOutcome, error) {
				close(runEntered)
				<-ctx.Done()
				return nil, ctx.Err()
			},
		}

		go session.run()
		<-runEntered

		const callers = 3
		errCh := make(chan error, callers)
		for i := 0; i < callers; i++ {
			go func() {
				errCh <- session.Close()
			}()
		}

		select {
		case <-closeEntered:
		case <-time.After(2 * time.Second):
			t.Fatal("timed out waiting for s.box.Close to start")
		}

		// While s.box.Close is still blocked, neither s.done nor any Close() caller may complete!
		select {
		case <-session.done:
			t.Fatal("s.done closed before s.box.Close completed")
		default:
		}
		select {
		case err := <-errCh:
			t.Fatalf("Close returned early while s.box.Close was still running: %v", err)
		case <-time.After(40 * time.Millisecond):
		}

		close(releaseClose)

		for i := 0; i < callers; i++ {
			select {
			case err := <-errCh:
				if !errors.Is(err, wantErr) {
					t.Fatalf("caller %d Close err = %v, want %v", i, err, wantErr)
				}
			case <-time.After(2 * time.Second):
				t.Fatalf("timed out waiting for Close caller %d", i)
			}
		}

		select {
		case <-session.done:
		default:
			t.Fatal("expected s.done to be closed after Close returned")
		}
		if got := boxCloseCalls.Load(); got != 1 {
			t.Fatalf("box close calls = %d, want 1", got)
		}
		if err := session.Close(); !errors.Is(err, wantErr) {
			t.Fatalf("subsequent Close err = %v, want %v", err, wantErr)
		}
	})

	t.Run("Start failure closes box before closing done", func(t *testing.T) {
		wantErr := errors.New("simulated start-failure box close error")
		closeEntered := make(chan struct{})
		releaseClose := make(chan struct{})

		ctx, cancel := context.WithCancel(context.Background())
		session := &SpeedTestSession{
			box: &BoxInstance{
				// nil Box causes box.Start() to fail synchronously
				closeRawBox: func(*box.Box) error {
					close(closeEntered)
					<-releaseClose
					return wantErr
				},
			},
			result: SpeedTestResult{
				ProfileKey: "start-fail-node",
				Mode:       SpeedTestModeDownload,
				Stage:      SpeedTestStagePending,
			},
			ctx:    ctx,
			cancel: cancel,
			done:   make(chan struct{}),
		}

		startErrCh := make(chan error, 1)
		go func() {
			startErrCh <- session.Start()
		}()

		select {
		case <-closeEntered:
		case <-time.After(2 * time.Second):
			t.Fatal("timed out waiting for box.Close on Start failure")
		}

		closeErrCh := make(chan error, 1)
		go func() {
			closeErrCh <- session.Close()
		}()

		// s.done must remain open and Close must stay blocked until box.Close finishes.
		select {
		case <-session.done:
			t.Fatal("s.done closed before box.Close completed on Start failure")
		default:
		}
		select {
		case err := <-closeErrCh:
			t.Fatalf("Close returned early before box.Close completed: %v", err)
		case <-time.After(40 * time.Millisecond):
		}

		close(releaseClose)

		if startErr := <-startErrCh; startErr == nil {
			t.Fatal("expected Start to fail on nil box")
		}
		if closeErr := <-closeErrCh; !errors.Is(closeErr, wantErr) {
			t.Fatalf("Close err = %v, want %v", closeErr, wantErr)
		}
		select {
		case <-session.done:
		default:
			t.Fatal("expected s.done to be closed after Start failure teardown")
		}
	})
}

func TestSpeedTestUploadFailureZeroCompletedRecordsUploadFailureStage(t *testing.T) {
	var serverURL string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/servers-primary":
			w.WriteHeader(http.StatusOK)
		case "/servers-fallback":
			w.Header().Set("Content-Type", "application/xml")
			_, _ = fmt.Fprintf(w, `<?xml version="1.0"?><settings><servers><server url="%s/speedtest/upload.php" lat="0" lon="0" name="Fixture" country="Testland" sponsor="Throne" id="42" host="fixture.invalid" /></servers></settings>`, serverURL)
		case "/speedtest/latency.txt", "/cf-latency":
			_, _ = w.Write([]byte("ok"))
		case "/speedtest/random1000x1000.jpg", "/simple.bin":
			_, _ = w.Write([]byte(strings.Repeat("d", 4096)))
		case "/speedtest/upload.php", "/cf-upload":
			_, _ = io.Copy(io.Discard, r.Body)
			http.Error(w, "upload failed", http.StatusServiceUnavailable)
		default:
			http.NotFound(w, r)
		}
	}))
	serverURL = server.URL
	defer server.Close()

	for _, mode := range []string{SpeedTestModeDownloadUpload, SpeedTestModeUpload} {
		t.Run("ookla_"+mode, func(t *testing.T) {
			cfg, err := newSpeedTestConfig(mode, 150, server.URL+"/servers-primary", server.URL+"/servers-fallback", server.URL+"/simple.bin")
			if err != nil {
				t.Fatal(err)
			}
			cfg.connections = 2
			cfg.uploadPayloadBytes = 1024

			session := &SpeedTestSession{
				result: SpeedTestResult{
					ProfileKey: "upload-fail",
					Mode:       mode,
					Stage:      SpeedTestStagePending,
				},
				done: make(chan struct{}),
			}
			outcome, runErr := executeSpeedTest(context.Background(), cfg, (&net.Dialer{}).DialContext, session.updateProgress)
			if runErr == nil {
				t.Fatal("expected upload failure")
			}
			session.finish(outcome, runErr)
			res := session.GetResult()
			if res.Stage != SpeedTestStageError {
				t.Fatalf("Stage = %q, want %q", res.Stage, SpeedTestStageError)
			}
			if res.FailureStage != SpeedTestStageUpload {
				t.Fatalf("FailureStage = %q, want %q", res.FailureStage, SpeedTestStageUpload)
			}
			if res.UploadBitsPerSecond != 0 || res.UploadBytes != 0 {
				t.Fatalf("failed zero-completion upload must keep zero upload metrics, got rate=%d bytes=%d", res.UploadBitsPerSecond, res.UploadBytes)
			}
			if mode == SpeedTestModeDownloadUpload && (res.DownloadBitsPerSecond <= 0 || res.DownloadBytes <= 0) {
				t.Fatalf("expected download metrics to be preserved on upload failure, got rate=%d bytes=%d", res.DownloadBitsPerSecond, res.DownloadBytes)
			}
		})
	}

	t.Run("cloudflare_fallback_upload_failure_stage", func(t *testing.T) {
		cfg, err := newSpeedTestConfig(SpeedTestModeDownloadUpload, 150, "", "", server.URL+"/simple.bin")
		if err != nil {
			t.Fatal(err)
		}
		cfg.connections = 2
		cfg.uploadPayloadBytes = 1024
		cfg.cloudflareLatencyURL = server.URL + "/cf-latency"
		cfg.cloudflareUploadURL = server.URL + "/cf-upload"

		session := &SpeedTestSession{
			result: SpeedTestResult{
				ProfileKey: "cf-upload-fail",
				Mode:       SpeedTestModeDownloadUpload,
				Stage:      SpeedTestStagePending,
			},
			done: make(chan struct{}),
		}
		outcome, runErr := executeCloudflareFallback(context.Background(), cfg, server.Client(), session.updateProgress)
		if runErr == nil {
			t.Fatal("expected cloudflare fallback upload failure")
		}
		session.finish(outcome, runErr)
		res := session.GetResult()
		if res.FailureStage != SpeedTestStageUpload {
			t.Fatalf("cloudflare fallback FailureStage = %q, want %q", res.FailureStage, SpeedTestStageUpload)
		}
		if res.DownloadBitsPerSecond <= 0 || res.DownloadBytes <= 0 {
			t.Fatalf("expected download metrics preserved on cloudflare upload failure, got rate=%d bytes=%d", res.DownloadBitsPerSecond, res.DownloadBytes)
		}
	})
}

func TestTransferPhaseSingleWorkerEOFDoesNotAbortHealthyPhase(t *testing.T) {
	t.Run("upload phase survives single-worker mid-phase io.EOF", func(t *testing.T) {
		var workerAssign atomic.Int32
		rate, transferred, err := runTransferPhase(
			context.Background(),
			&http.Client{},
			SpeedTestStageUpload,
			120*time.Millisecond,
			2,
			func(ctx context.Context, attempt int, total *atomic.Int64, completed *atomic.Int64) error {
				id := workerAssign.Add(1)
				if id == 1 && attempt == 0 {
					// First worker succeeds once, then simulates a mid-phase EOF on next request.
					total.Add(4096)
					completed.Add(1)
					return nil
				}
				if id == 3 {
					return fmt.Errorf("simulated peer close: %w", io.EOF)
				}
				total.Add(4096)
				completed.Add(1)
				select {
				case <-ctx.Done():
					return ctx.Err()
				case <-time.After(10 * time.Millisecond):
					return nil
				}
			},
			func(int64, int64) {},
		)
		if err != nil {
			t.Fatalf("expected healthy upload phase to survive single-worker io.EOF, got %v", err)
		}
		if rate <= 0 || transferred <= 0 {
			t.Fatalf("expected positive upload metrics, got rate=%d bytes=%d", rate, transferred)
		}
	})

	t.Run("download phase survives single-worker io.EOF while sibling succeeds", func(t *testing.T) {
		var calls atomic.Int32
		rate, transferred, err := runTransferPhase(
			context.Background(),
			&http.Client{},
			SpeedTestStageDownload,
			120*time.Millisecond,
			2,
			func(ctx context.Context, attempt int, total *atomic.Int64, _ *atomic.Int64) error {
				if calls.Add(1) == 1 {
					return io.EOF
				}
				total.Add(2048)
				select {
				case <-ctx.Done():
					return ctx.Err()
				case <-time.After(10 * time.Millisecond):
					return nil
				}
			},
			func(int64, int64) {},
		)
		if err != nil {
			t.Fatalf("expected healthy download phase to survive single-worker io.EOF, got %v", err)
		}
		if rate <= 0 || transferred <= 0 {
			t.Fatalf("expected positive download metrics, got rate=%d bytes=%d", rate, transferred)
		}
	})
}

func TestSpeedTestSessionStartNilAndPreCancelledHardening(t *testing.T) {
	t.Run("nil receiver returns error without panicking", func(t *testing.T) {
		var s *SpeedTestSession
		if err := s.Start(); err == nil {
			t.Fatal("expected error from nil SpeedTestSession.Start()")
		}
	})

	t.Run("cancelled before Start does not start box and closes done", func(t *testing.T) {
		ctx, cancel := context.WithCancel(context.Background())
		cancel()
		var boxClosed atomic.Int32
		session := &SpeedTestSession{
			box: &BoxInstance{
				closeRawBox: func(*box.Box) error {
					boxClosed.Add(1)
					return nil
				},
			},
			ctx:    ctx,
			cancel: cancel,
			done:   make(chan struct{}),
		}

		err := session.Start()
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("Start() err = %v, want context.Canceled", err)
		}
		select {
		case <-session.done:
		default:
			t.Fatal("expected s.done to be closed when Start aborts on pre-cancelled session")
		}
		if got := boxClosed.Load(); got != 1 {
			t.Fatalf("expected box.Close called once, got %d", got)
		}
		if res := session.GetResult(); !res.Done || !res.Cancelled || res.Stage != SpeedTestStageCancelled {
			t.Fatalf("unexpected result after pre-cancelled Start: %+v", res)
		}
		if err := session.Close(); err != nil {
			t.Fatalf("Close() err = %v", err)
		}
	})
}
