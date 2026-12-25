package libcore

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"encoding/xml"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"path"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/Mahdi-zarei/speedtest-go/speedtest"
	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	M "github.com/sagernet/sing/common/metadata"
)

const (
	SpeedTestModeDownloadUpload = "download_upload"
	SpeedTestModeDownload       = "download"
	SpeedTestModeUpload         = "upload"
	SpeedTestModeSimpleDownload = "simple_download"

	SpeedTestStagePending   = "pending"
	SpeedTestStageDiscovery = "discovery"
	SpeedTestStageLatency   = "latency"
	SpeedTestStageDownload  = "download"
	SpeedTestStageUpload    = "upload"
	SpeedTestStageComplete  = "complete"
	SpeedTestStageCancelled = "cancelled"
	SpeedTestStageError     = "error"

	DefaultSpeedTestTimeoutMs        = int32(10000)
	DefaultSpeedTestConnections      = 8
	DefaultSpeedTestServerListURL    = "https://www.speedtest.net/api/js/servers"
	FallbackSpeedTestServerListURL   = "https://www.speedtest.net/speedtest-servers-static.php"
	DefaultSimpleDownloadURL         = "https://speed.cloudflare.com/__down?bytes=200000000"
	DefaultCloudflareUploadURL       = "https://speed.cloudflare.com/__up"
	DefaultCloudflareLatencyURL      = "https://speed.cloudflare.com/__down?bytes=0"
	speedTestBrowserUserAgent        = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
	speedTestDownloadImageSize       = 1000
	speedTestUploadPayloadBytes      = int64(999490)
	speedTestUploadInitialChunkBytes = int64(64 << 10)
	speedTestUploadMediumChunkBytes  = int64(256 << 10)
	speedTestSampleInterval          = 100 * time.Millisecond
	speedTestMaximumServerListBytes  = 4 * 1024 * 1024
	speedTestMaxControlDrainBytes    = 64 << 10
)

// SpeedTestResult is an immutable snapshot returned to Android. All rates use
// bits per second and all byte counters contain bytes actually transferred.
type SpeedTestResult struct {
	ProfileKey            string
	Mode                  string
	Stage                 string
	DownloadBitsPerSecond int64
	UploadBitsPerSecond   int64
	DownloadBytes         int64
	UploadBytes           int64
	LatencyMs             int64
	DownloadLatencyMs     int64
	UploadLatencyMs       int64
	FailureStage          string
	ServerID              string
	ServerName            string
	ServerCountry         string
	ServerSponsor         string
	Error                 string
	Cancelled             bool
	Done                  bool
}

type speedTestConfig struct {
	measureLoadedLatency  bool
	mode                  string
	timeout               time.Duration
	connections           int
	serverListURL         string
	fallbackServerListURL string
	simpleDownloadURL     string
	cloudflareLatencyURL  string
	cloudflareUploadURL   string
	downloadImageSize     int
	uploadPayloadBytes    int64
	usingProxyOutbound    bool
	proxyLookupHost       func(ctx context.Context, host string) ([]netip.Addr, error)
}

type speedTestProgress struct {
	stage                 string
	downloadBitsPerSecond int64
	uploadBitsPerSecond   int64
	downloadBytes         int64
	uploadBytes           int64
	latencyMs             int64
	server                *speedtest.Server
}

type speedTestOutcome struct {
	downloadLatencyMs     int64
	uploadLatencyMs       int64
	downloadBitsPerSecond int64
	uploadBitsPerSecond   int64
	downloadBytes         int64
	uploadBytes           int64
	latencyMs             int64
	server                *speedtest.Server
}

type speedTestDialer func(ctx context.Context, network string, address string) (net.Conn, error)
type speedTestProgressFunc func(progress speedTestProgress)

// SpeedTestSession owns one isolated test box and one cancellable speed test.
// Start is asynchronous; Android polls GetResult until Done becomes true.
type SpeedTestSession struct {
	access sync.RWMutex

	box    *BoxInstance
	config speedTestConfig
	result SpeedTestResult

	ctx      context.Context
	cancel   context.CancelFunc
	done     chan struct{}
	doneOnce sync.Once

	closeOnce sync.Once
	closeErr  error

	runOverride func() (*speedTestOutcome, error)
	started     bool
	closed      bool
}

// NewSpeedTestSession creates a speed-test box without a PlatformLogWriter,
// preserving the existing per-box platform wrapper, interface monitor and fd
// protect behavior. Empty URLs select the Throne-compatible defaults.
func NewSpeedTestSession(
	profileKey string,
	boxConfig string,
	localTransport LocalDNSTransport,
	mode string,
	timeoutMs int32,
	serverListURL string,
	fallbackServerListURL string,
	simpleDownloadURL string,
	measureLoadedLatency bool,
) (*SpeedTestSession, error) {
	config, err := newSpeedTestConfig(mode, timeoutMs, serverListURL, fallbackServerListURL, simpleDownloadURL)
	if err != nil {
		return nil, err
	}

	config.measureLoadedLatency = measureLoadedLatency
	testBox, err := NewTestSingBoxInstance(boxConfig, localTransport)
	if err != nil {
		return nil, fmt.Errorf("create speed-test box: %w", err)
	}

	ctx, cancel := context.WithCancel(context.Background())
	return &SpeedTestSession{
		box:    testBox,
		config: config,
		result: SpeedTestResult{
			ProfileKey: profileKey,
			Mode:       config.mode,
			Stage:      SpeedTestStagePending,
		},
		ctx:    ctx,
		cancel: cancel,
		done:   make(chan struct{}),
	}, nil
}

func newSpeedTestConfig(
	mode string,
	timeoutMs int32,
	serverListURL string,
	fallbackServerListURL string,
	simpleDownloadURL string,
) (speedTestConfig, error) {
	if mode == "" {
		mode = SpeedTestModeDownloadUpload
	}
	switch mode {
	case SpeedTestModeDownloadUpload, SpeedTestModeDownload, SpeedTestModeUpload, SpeedTestModeSimpleDownload:
	default:
		return speedTestConfig{}, fmt.Errorf("unsupported speed-test mode %q", mode)
	}
	if timeoutMs <= 0 {
		timeoutMs = DefaultSpeedTestTimeoutMs
	}
	if serverListURL == "" {
		serverListURL = DefaultSpeedTestServerListURL
	}
	if fallbackServerListURL == "" {
		fallbackServerListURL = FallbackSpeedTestServerListURL
	}
	if simpleDownloadURL == "" {
		simpleDownloadURL = DefaultSimpleDownloadURL
	}

	if err := validateSpeedTestURL(simpleDownloadURL); err != nil {
		return speedTestConfig{}, fmt.Errorf("invalid simple download URL: %w", err)
	}
	if mode != SpeedTestModeSimpleDownload {
		if err := validateSpeedTestURL(serverListURL); err != nil {
			return speedTestConfig{}, fmt.Errorf("invalid server-list URL: %w", err)
		}
		if err := validateSpeedTestURL(fallbackServerListURL); err != nil {
			return speedTestConfig{}, fmt.Errorf("invalid fallback server-list URL: %w", err)
		}
	}

	return speedTestConfig{
		mode:                  mode,
		timeout:               time.Duration(timeoutMs) * time.Millisecond,
		connections:           DefaultSpeedTestConnections,
		serverListURL:         serverListURL,
		fallbackServerListURL: fallbackServerListURL,
		simpleDownloadURL:     simpleDownloadURL,
		downloadImageSize:     speedTestDownloadImageSize,
		uploadPayloadBytes:    speedTestUploadPayloadBytes,
	}, nil
}

func validateSpeedTestURL(value string) error {
	parsed, err := url.Parse(value)
	if err != nil {
		return err
	}
	if parsed.Host == "" || (parsed.Scheme != "http" && parsed.Scheme != "https") {
		return errors.New("URL must use http or https and include a host")
	}
	return nil
}

// Start starts the box synchronously, then runs network work asynchronously.
func (s *SpeedTestSession) Start() error {
	if s == nil {
		return errors.New("speed-test session is nil")
	}
	s.access.Lock()
	if s.closed {
		s.access.Unlock()
		return errors.New("speed-test session is closed")
	}
	if s.started {
		s.access.Unlock()
		return errors.New("speed-test session is already started")
	}
	s.started = true
	s.access.Unlock()

	s.access.Lock()
	closed := s.closed
	s.access.Unlock()
	if closed || (s.ctx != nil && s.ctx.Err() != nil) {
		err := errors.New("speed-test session is closed")
		if !closed && s.ctx != nil && s.ctx.Err() != nil {
			err = s.ctx.Err()
		}
		defer s.signalDone()
		s.finish(nil, err)
		if s.box != nil {
			_ = s.box.Close()
		}
		return err
	}

	// Keep the obvious uninitialized-box error synchronous for callers, but run
	// the potentially blocking s.box.Start() on a lifecycle goroutine so Cancel()
	// and Close() are never held hostage by a component that ignores b.ctx.
	if s.box == nil || s.box.Box == nil {
		err := errors.New("speed-test box is nil")
		defer s.signalDone()
		s.finish(nil, err)
		if s.box != nil {
			_ = s.box.Close()
		}
		return err
	}

	go func() {
		if err := s.box.Start(); err != nil {
			defer s.signalDone()
			s.finish(nil, fmt.Errorf("start speed-test box: %w", err))
			if s.box != nil {
				_ = s.box.Close()
			}
			return
		}
		s.access.RLock()
		closedAfterStart := s.closed
		s.access.RUnlock()
		if closedAfterStart || (s.ctx != nil && s.ctx.Err() != nil) {
			defer s.signalDone()
			err := errors.New("speed-test session is closed")
			if !closedAfterStart && s.ctx != nil && s.ctx.Err() != nil {
				err = s.ctx.Err()
			}
			s.finish(nil, err)
			if s.box != nil {
				_ = s.box.Close()
			}
			return
		}
		s.run()
	}()
	return nil
}

func (s *SpeedTestSession) run() {
	defer s.signalDone()
	defer func() {
		if r := recover(); r != nil {
			s.finish(nil, fmt.Errorf("speed-test session panic: %v", r))
		}
		if s.box != nil {
			_ = s.box.Close()
		}
	}()

	if s.runOverride != nil {
		outcome, err := s.runOverride()
		s.finish(outcome, err)
		return
	}
	if s.box == nil || s.box.Box == nil {
		s.finish(nil, errors.New("speed-test box is not initialized"))
		return
	}

	// WHY: resolveStrictProxyDialer handles "proxy" outbounds, WireGuard "proxy"
	// endpoints, custom full-config Default() outbounds, and iterative OutboundGroup
	// unwrapping while rejecting direct/block/dns leaves.
	proxyDialer, err := resolveStrictProxyDialer(s.box.Box)
	if err != nil {
		s.finish(nil, fmt.Errorf("resolve speed-test proxy outbound: %w", err))
		return
	}

	runCfg := s.config
	runCfg.usingProxyOutbound = true
	if s.box.dnsRouter != nil && s.box.dnsTransportManager != nil {
		if remoteTransport := selectSpeedTestRemoteTransport(s.box.dnsTransportManager); remoteTransport != nil {
			dnsRouter := s.box.dnsRouter
			runCfg.proxyLookupHost = func(ctx context.Context, host string) ([]netip.Addr, error) {
				return dnsRouter.Lookup(ctx, host, adapter.DNSQueryOptions{
					Transport: remoteTransport,
				})
			}
		}
	}

	dialerFunc := func(ctx context.Context, network string, address string) (net.Conn, error) {
		return proxyDialer.DialContext(ctx, network, M.ParseSocksaddr(address))
	}
	outcome, err := executeSpeedTest(s.ctx, runCfg, dialerFunc, s.updateProgress)
	s.finish(outcome, err)
}

func isSpeedTestRemoteDNSTransport(tr adapter.DNSTransport) bool {
	if tr == nil {
		return false
	}
	if tr.Type() == C.DNSTypeFakeIP || tr.Type() == C.DNSTypeLocal {
		return false
	}
	switch tr.Tag() {
	case "dns-local", "dns-direct":
		return false
	}
	return true
}

func selectSpeedTestRemoteTransport(mgr adapter.DNSTransportManager) adapter.DNSTransport {
	if mgr == nil {
		return nil
	}
	if tr, ok := mgr.Transport("dns-remote"); ok && isSpeedTestRemoteDNSTransport(tr) {
		return tr
	}
	if def := mgr.Default(); isSpeedTestRemoteDNSTransport(def) {
		return def
	}
	for _, tr := range mgr.Transports() {
		if isSpeedTestRemoteDNSTransport(tr) {
			return tr
		}
	}
	return nil
}

func (s *SpeedTestSession) updateProgress(progress speedTestProgress) {
	s.access.Lock()
	defer s.access.Unlock()
	if s.result.Done {
		return
	}
	s.result.Stage = progress.stage
	s.result.DownloadBitsPerSecond = progress.downloadBitsPerSecond
	s.result.UploadBitsPerSecond = progress.uploadBitsPerSecond
	s.result.DownloadBytes = progress.downloadBytes
	s.result.UploadBytes = progress.uploadBytes
	if progress.server != nil {
		s.result.LatencyMs = progress.latencyMs
		s.result.ServerID = progress.server.ID
		s.result.ServerName = progress.server.Name
		s.result.ServerCountry = progress.server.Country
		s.result.ServerSponsor = progress.server.Sponsor
	}
}

func (s *SpeedTestSession) finish(outcome *speedTestOutcome, runErr error) {
	s.access.Lock()
	if s.result.Done {
		s.access.Unlock()
		return
	}
	if outcome != nil {
		s.result.DownloadBitsPerSecond = outcome.downloadBitsPerSecond
		s.result.UploadBitsPerSecond = outcome.uploadBitsPerSecond
		s.result.DownloadBytes = outcome.downloadBytes
		s.result.UploadBytes = outcome.uploadBytes
		s.result.LatencyMs = outcome.latencyMs
		s.result.DownloadLatencyMs = outcome.downloadLatencyMs
		s.result.UploadLatencyMs = outcome.uploadLatencyMs
		if outcome.server != nil {
			s.result.ServerID = outcome.server.ID
			s.result.ServerName = outcome.server.Name
			s.result.ServerCountry = outcome.server.Country
			s.result.ServerSponsor = outcome.server.Sponsor
		}
	}
	if runErr == nil {
		s.result.Stage = SpeedTestStageComplete
	} else if errors.Is(runErr, context.Canceled) {
		s.result.Stage = SpeedTestStageCancelled
		s.result.Cancelled = true
	} else {
		s.result.FailureStage = s.result.Stage
		s.result.Stage = SpeedTestStageError
		s.result.Error = runErr.Error()
	}
	s.result.Done = true
	s.access.Unlock()
}

func (s *SpeedTestSession) signalDone() {
	s.doneOnce.Do(func() {
		if s.done != nil {
			close(s.done)
		}
	})
}

// GetResult returns a copy so callers cannot mutate live session state.
func (s *SpeedTestSession) GetResult() *SpeedTestResult {
	if s == nil {
		return &SpeedTestResult{}
	}
	s.access.RLock()
	defer s.access.RUnlock()
	result := s.result
	return &result
}

// Cancel stops the current request, aborts any in-progress box startup, and cancels remaining phase work.
func (s *SpeedTestSession) Cancel() {
	if s == nil {
		return
	}
	if s.cancel != nil {
		s.cancel()
	}
	if s.box != nil {
		s.box.CancelPendingOperations()
	}
}

// Close cancels the session, aborts any in-progress box startup, waits for an active run and releases its box.
func (s *SpeedTestSession) Close() error {
	if s == nil {
		return nil
	}
	s.closeOnce.Do(func() {
		s.access.Lock()
		s.closed = true
		started := s.started
		s.access.Unlock()

		if s.cancel != nil {
			s.cancel()
		}
		if s.box != nil {
			s.box.CancelPendingOperations()
		}
		if started && s.done != nil {
			select {
			case <-s.done:
			case <-time.After(5 * time.Second):
				// A component inside box.Start() ignored cancellation: never block
				// the caller forever waiting on a lifecycle goroutine that still holds
				// the box mutex. Leave teardown to that goroutine when it unblocks.
				s.closeErr = errors.New("speed-test session close timed out waiting for box startup/teardown")
				s.finish(nil, s.closeErr)
				s.signalDone()
				return
			}
		}
		if s.box != nil {
			s.closeErr = s.box.Close()
		}
	})
	return s.closeErr
}

func wrapSpeedTestDialer(dialer speedTestDialer, config speedTestConfig) speedTestDialer {
	if dialer == nil {
		base := &net.Dialer{Timeout: config.timeout}
		dialer = base.DialContext
	}
	return func(ctx context.Context, network string, address string) (net.Conn, error) {
		if !requiresPublicDialAddr(ctx) {
			return dialer(ctx, network, address)
		}
		host, port, err := net.SplitHostPort(address)
		if err != nil {
			return nil, err
		}
		cleanHost := strings.ToLower(strings.TrimSuffix(strings.Trim(host, "[]"), "."))
		if isForbiddenRedirectHost(cleanHost) {
			return nil, fmt.Errorf("%w: private or local speed-test target %q", errUnsafeRedirect, host)
		}
		if ip, parseErr := netip.ParseAddr(cleanHost); parseErr == nil {
			if isForbiddenRedirectAddr(ip) {
				return nil, fmt.Errorf("%w: non-public speed-test target IP %s", errUnsafeRedirect, ip)
			}
			return dialer(ctx, network, net.JoinHostPort(ip.Unmap().String(), port))
		}
		if !config.usingProxyOutbound {
			targets, resolveErr := resolvePublicDialAddresses(ctx, address)
			if resolveErr != nil {
				return nil, resolveErr
			}
			var lastErr error
			for _, target := range targets {
				conn, dialErr := dialer(ctx, network, target)
				if dialErr == nil {
					return conn, nil
				}
				lastErr = dialErr
			}
			return nil, lastErr
		}
		if config.proxyLookupHost != nil {
			addrs, lookupErr := config.proxyLookupHost(ctx, cleanHost)
			if lookupErr != nil {
				return nil, lookupErr
			}
			if len(addrs) == 0 {
				return nil, &net.DNSError{Err: "no such host", Name: cleanHost, IsNotFound: true}
			}
			targets := make([]string, 0, len(addrs))
			for _, addr := range addrs {
				unmapped := addr.Unmap()
				if isForbiddenRedirectAddr(unmapped) {
					return nil, fmt.Errorf("%w: speed-test host %q resolved to non-public IP %s", errUnsafeRedirect, host, unmapped)
				}
				targets = append(targets, net.JoinHostPort(unmapped.String(), port))
			}
			var lastErr error
			for _, target := range targets {
				conn, dialErr := dialer(ctx, network, target)
				if dialErr == nil {
					return conn, nil
				}
				lastErr = dialErr
			}
			return nil, lastErr
		}
		return nil, fmt.Errorf("%w: no proxy DNS resolver available to validate speed-test target %q", errUnsafeRedirect, host)
	}
}

func executeSpeedTest(
	ctx context.Context,
	config speedTestConfig,
	dialer speedTestDialer,
	progress speedTestProgressFunc,
) (*speedTestOutcome, error) {
	if err := validateSpeedTestURL(config.simpleDownloadURL); err != nil {
		return &speedTestOutcome{}, fmt.Errorf("invalid simple download URL: %w", err)
	}
	guardedDialer := wrapSpeedTestDialer(dialer, config)
	transport := &http.Transport{
		DialContext:           guardedDialer,
		ForceAttemptHTTP2:     true,
		MaxIdleConns:          config.connections * 4,
		MaxIdleConnsPerHost:   config.connections,
		IdleConnTimeout:       30 * time.Second,
		TLSHandshakeTimeout:   config.timeout,
		ExpectContinueTimeout: time.Second,
	}
	if roots := currentRootCAs(); roots != nil {
		transport.TLSClientConfig = &tls.Config{RootCAs: roots}
	}
	defer transport.CloseIdleConnections()
	client := &http.Client{
		Transport:     transport,
		CheckRedirect: validateRedirectPolicy,
	}
	outcome := &speedTestOutcome{}

	if config.mode == SpeedTestModeSimpleDownload {
		progress(speedTestProgress{stage: SpeedTestStageDownload})
		finishProbe := watchLoadedLatency(ctx, client, config.measureLoadedLatency, config.simpleDownloadURL, http.MethodHead)
		rate, transferred, err := runSimpleDownload(ctx, client, config.simpleDownloadURL, config.timeout, progress)
		outcome.downloadLatencyMs = finishProbe()
		outcome.downloadBitsPerSecond = rate
		outcome.downloadBytes = transferred
		return outcome, err
	}

	discoveryCtx, cancelDiscovery := context.WithTimeout(ctx, config.timeout)
	progress(speedTestProgress{stage: SpeedTestStageDiscovery})
	servers, discoveryURL, err := fetchSpeedTestServers(discoveryCtx, client, config.serverListURL, config.fallbackServerListURL)
	var selected *speedtest.Server
	var latency time.Duration
	if err == nil {
		progress(speedTestProgress{stage: SpeedTestStageLatency})
		selected, latency, err = selectLowestLatencyServer(discoveryCtx, client, servers, discoveryURL)
	}
	cancelDiscovery()
	if err != nil {
		if ctxErr := ctx.Err(); ctxErr != nil {
			return outcome, ctxErr
		}
		// WHY: Datacenter VPS exit IPs frequently trigger Cloudflare/WAF 403s on www.speedtest.net
		// or block outbound TCP port 8080 used by Ookla servers. When using default Speedtest URLs
		// and the session itself has not been cancelled, seamlessly fall back to Cloudflare HTTPS (443).
		if config.serverListURL == DefaultSpeedTestServerListURL {
			cfOutcome, cfErr := executeCloudflareFallback(ctx, config, client, progress)
			if cfErr == nil {
				return cfOutcome, nil
			}
			if ctxErr := ctx.Err(); ctxErr != nil {
				return cfOutcome, ctxErr
			}
			if cfOutcome != nil && (cfOutcome.downloadBitsPerSecond > 0 || cfOutcome.downloadBytes > 0 || cfOutcome.latencyMs > 0) {
				return cfOutcome, cfErr
			}
		}
		return outcome, fmt.Errorf("select speed-test server: %w", err)
	}
	outcome.server = selected
	candidateCtx := ctx
	if !isSameURLAuthority(selected.URL, discoveryURL) {
		candidateCtx = withCrossOriginRedirectGuard(ctx)
	}
	latencyURL, _ := deriveSpeedTestLatencyURL(selected.URL)
	outcome.latencyMs = latency.Milliseconds()
	progress(speedTestProgress{
		stage:     SpeedTestStageLatency,
		latencyMs: outcome.latencyMs,
		server:    selected,
	})

	if config.mode == SpeedTestModeDownloadUpload || config.mode == SpeedTestModeDownload {
		progress(speedTestProgress{stage: SpeedTestStageDownload})
		downloadURL, err := deriveSpeedTestDownloadURL(selected.URL, config.downloadImageSize)
		if err != nil {
			return outcome, fmt.Errorf("derive speed-test download URL: %w", err)
		}
		finishProbe := watchLoadedLatency(candidateCtx, client, config.measureLoadedLatency, latencyURL, http.MethodGet)
		rate, transferred, err := runTransferPhase(
			candidateCtx,
			client,
			SpeedTestStageDownload,
			config.timeout,
			config.connections,
			func(requestCtx context.Context, _ int, total *atomic.Int64, _ *atomic.Int64) error {
				return downloadSpeedTestPayload(requestCtx, client, downloadURL, total)
			},
			func(rate int64, total int64) {
				progress(speedTestProgress{
					stage:                 SpeedTestStageDownload,
					downloadBitsPerSecond: rate,
					downloadBytes:         total,
				})
			},
		)
		outcome.downloadLatencyMs = finishProbe()
		outcome.downloadBitsPerSecond = rate
		outcome.downloadBytes = transferred
		if err != nil {
			return outcome, fmt.Errorf("download speed test: %w", err)
		}
	}

	if config.mode == SpeedTestModeDownloadUpload || config.mode == SpeedTestModeUpload {
		progress(speedTestProgress{
			stage:                 SpeedTestStageUpload,
			downloadBitsPerSecond: outcome.downloadBitsPerSecond,
			downloadBytes:         outcome.downloadBytes,
		})
		finishProbe := watchLoadedLatency(candidateCtx, client, config.measureLoadedLatency, latencyURL, http.MethodGet)
		rate, transferred, err := runTransferPhase(
			candidateCtx,
			client,
			SpeedTestStageUpload,
			config.timeout,
			config.connections,
			func(requestCtx context.Context, attempt int, total *atomic.Int64, completed *atomic.Int64) error {
				chunkBytes := uploadChunkBytesForAttempt(attempt, config.uploadPayloadBytes)
				return uploadSpeedTestPayload(requestCtx, client, selected.URL, chunkBytes, total, completed)
			},
			func(rate int64, total int64) {
				progress(speedTestProgress{
					stage:                 SpeedTestStageUpload,
					downloadBitsPerSecond: outcome.downloadBitsPerSecond,
					uploadBitsPerSecond:   rate,
					downloadBytes:         outcome.downloadBytes,
					uploadBytes:           total,
				})
			},
		)
		outcome.uploadLatencyMs = finishProbe()
		outcome.uploadBitsPerSecond = rate
		outcome.uploadBytes = transferred
		if err != nil {
			return outcome, fmt.Errorf("upload speed test: %w", err)
		}
	}

	return outcome, nil
}

func executeCloudflareFallback(
	ctx context.Context,
	config speedTestConfig,
	client *http.Client,
	progress speedTestProgressFunc,
) (*speedTestOutcome, error) {
	cfLatencyURL := config.cloudflareLatencyURL
	if cfLatencyURL == "" {
		cfLatencyURL = DefaultCloudflareLatencyURL
	}
	cfUploadURL := config.cloudflareUploadURL
	if cfUploadURL == "" {
		cfUploadURL = DefaultCloudflareUploadURL
	}
	cfServer := &speedtest.Server{
		ID:      "cloudflare",
		Name:    "Cloudflare",
		Country: "Global",
		Sponsor: "Cloudflare",
		URL:     cfUploadURL,
	}
	outcome := &speedTestOutcome{server: cfServer}

	latencyCtx, cancelLatency := context.WithTimeout(ctx, min(config.timeout, 5*time.Second))
	if req, reqErr := http.NewRequestWithContext(latencyCtx, http.MethodGet, cfLatencyURL, nil); reqErr == nil {
		req.Header.Set("User-Agent", speedTestBrowserUserAgent)
		req.Header.Set("Referer", "https://speed.cloudflare.com/")
		started := time.Now()
		if resp, doErr := client.Do(req); doErr == nil {
			_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, speedTestMaxControlDrainBytes))
			_ = resp.Body.Close()
			if resp.StatusCode >= http.StatusOK && resp.StatusCode < http.StatusMultipleChoices {
				outcome.latencyMs = max(1, time.Since(started).Milliseconds())
			}
		}
	}
	cancelLatency()
	if ctxErr := ctx.Err(); ctxErr != nil {
		return outcome, ctxErr
	}

	progress(speedTestProgress{
		stage:     SpeedTestStageLatency,
		latencyMs: outcome.latencyMs,
		server:    cfServer,
	})

	if config.mode == SpeedTestModeDownloadUpload || config.mode == SpeedTestModeDownload {
		progress(speedTestProgress{stage: SpeedTestStageDownload})
		finishProbe := watchLoadedLatency(ctx, client, config.measureLoadedLatency, config.simpleDownloadURL, http.MethodHead)
		rate, transferred, err := runSimpleDownload(ctx, client, config.simpleDownloadURL, config.timeout, progress)
		outcome.downloadLatencyMs = finishProbe()
		outcome.downloadBitsPerSecond = rate
		outcome.downloadBytes = transferred
		if err != nil {
			return outcome, err
		}
	}

	if config.mode == SpeedTestModeDownloadUpload || config.mode == SpeedTestModeUpload {
		progress(speedTestProgress{
			stage:                 SpeedTestStageUpload,
			downloadBitsPerSecond: outcome.downloadBitsPerSecond,
			downloadBytes:         outcome.downloadBytes,
		})
		finishProbe := watchLoadedLatency(ctx, client, config.measureLoadedLatency, cfLatencyURL, http.MethodGet)
		rate, transferred, err := runTransferPhase(
			ctx,
			client,
			SpeedTestStageUpload,
			config.timeout,
			min(config.connections, 4),
			func(requestCtx context.Context, attempt int, total *atomic.Int64, completed *atomic.Int64) error {
				chunkBytes := uploadChunkBytesForAttempt(attempt, config.uploadPayloadBytes)
				return uploadSpeedTestPayload(requestCtx, client, cfUploadURL, chunkBytes, total, completed)
			},
			func(rate int64, total int64) {
				progress(speedTestProgress{
					stage:                 SpeedTestStageUpload,
					downloadBitsPerSecond: outcome.downloadBitsPerSecond,
					uploadBitsPerSecond:   rate,
					downloadBytes:         outcome.downloadBytes,
					uploadBytes:           total,
				})
			},
		)
		outcome.uploadLatencyMs = finishProbe()
		outcome.uploadBitsPerSecond = rate
		outcome.uploadBytes = transferred
		if err != nil {
			return outcome, err
		}
	}
	return outcome, nil
}

func fetchSpeedTestServers(
	ctx context.Context,
	client *http.Client,
	primaryURL string,
	fallbackURL string,
) (speedtest.Servers, string, error) {
	primaryServers, primaryErr := fetchSpeedTestServerList(ctx, client, primaryURL)
	if primaryErr == nil && len(primaryServers) > 0 {
		return primaryServers, primaryURL, nil
	}

	fallbackServers, fallbackErr := fetchSpeedTestServerList(ctx, client, fallbackURL)
	if fallbackErr == nil && len(fallbackServers) > 0 {
		return fallbackServers, fallbackURL, nil
	}
	if primaryErr != nil && fallbackErr != nil {
		return nil, "", fmt.Errorf("primary endpoint: %v; fallback endpoint: %v", primaryErr, fallbackErr)
	}
	return nil, "", speedtest.ErrServerNotFound
}

func fetchSpeedTestServerList(ctx context.Context, client *http.Client, endpoint string) (speedtest.Servers, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("User-Agent", speedTestBrowserUserAgent)
	req.Header.Set("Accept", "application/json, text/xml, application/xml, */*;q=0.8")
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if err := requireSuccessfulStatus(resp); err != nil {
		return nil, err
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, speedTestMaximumServerListBytes+1))
	if err != nil {
		return nil, err
	}
	if len(body) > speedTestMaximumServerListBytes {
		return nil, errors.New("server list exceeds size limit")
	}
	if len(strings.TrimSpace(string(body))) == 0 {
		return nil, speedtest.ErrServerNotFound
	}
	return decodeSpeedTestServers(body)
}

func decodeSpeedTestServers(body []byte) (speedtest.Servers, error) {
	var servers speedtest.Servers
	if err := json.Unmarshal(body, &servers); err == nil && len(servers) > 0 {
		return servers, nil
	}

	var document struct {
		Servers speedtest.Servers `xml:"servers>server"`
	}
	if err := xml.Unmarshal(body, &document); err != nil {
		return nil, fmt.Errorf("decode server list: %w", err)
	}
	if len(document.Servers) == 0 {
		return nil, speedtest.ErrServerNotFound
	}
	return document.Servers, nil
}

const maxSpeedTestProbeServers = 32

// validateSpeedTestCandidateURL ensures a discovered speedtest server URL uses
// http or https without credentials and does not target loopback, RFC1918,
// CGNAT, FakeIP, or link-local SSRF addresses (unless matching an explicit
// local test discovery authority).
//
// WHY: Ookla's https://www.speedtest.net/api/js/servers directory returns
// candidate URLs using cleartext http://<host>:8080/speedtest/upload.php, so
// candidate selection must not treat http:// entries from an https:// directory
// as an HTTP 3xx redirect downgrade.
func isSameURLAuthority(candidateURL string, discoveryURL string) bool {
	if candidateURL == "" || discoveryURL == "" {
		return false
	}
	candParsed, err1 := url.Parse(strings.TrimSpace(candidateURL))
	discParsed, err2 := url.Parse(strings.TrimSpace(discoveryURL))
	if err1 != nil || err2 != nil || candParsed.Host == "" || discParsed.Host == "" {
		return false
	}
	return strings.EqualFold(candParsed.Host, discParsed.Host)
}

func validateSpeedTestCandidateURL(candidateURL string, discoveryURL string) error {
	parsed, err := url.Parse(strings.TrimSpace(candidateURL))
	if err != nil || parsed.Host == "" {
		return fmt.Errorf("%w: invalid candidate server URL", errUnsafeRedirect)
	}
	scheme := strings.ToLower(parsed.Scheme)
	if scheme != "http" && scheme != "https" {
		return fmt.Errorf("%w: unsupported scheme %q", errUnsafeRedirect, scheme)
	}
	if parsed.User != nil {
		return fmt.Errorf("%w: candidate server URL must not embed credentials", errUnsafeRedirect)
	}
	targetHost := strings.ToLower(strings.TrimSuffix(parsed.Hostname(), "."))
	if isForbiddenRedirectHost(targetHost) {
		if !isSameURLAuthority(candidateURL, discoveryURL) {
			return fmt.Errorf("%w: private or local speed-test server target", errUnsafeRedirect)
		}
	}
	return nil
}

func selectLowestLatencyServer(
	ctx context.Context,
	client *http.Client,
	servers speedtest.Servers,
	discoveryURL string,
) (*speedtest.Server, time.Duration, error) {
	type latencyResult struct {
		server  *speedtest.Server
		latency time.Duration
		err     error
	}

	var firstErr error
	candidates := make(speedtest.Servers, 0, min(len(servers), maxSpeedTestProbeServers))
	for _, candidate := range servers {
		if candidate == nil || candidate.URL == "" {
			continue
		}
		if err := validateSpeedTestCandidateURL(candidate.URL, discoveryURL); err != nil {
			if firstErr == nil {
				firstErr = err
			}
			continue
		}
		candidates = append(candidates, candidate)
		if len(candidates) >= maxSpeedTestProbeServers {
			break
		}
	}

	results := make(chan latencyResult, len(candidates))
	sem := make(chan struct{}, 16)
	var waitGroup sync.WaitGroup
	for _, candidate := range candidates {
		server := candidate
		waitGroup.Add(1)
		go func() {
			defer waitGroup.Done()
			select {
			case sem <- struct{}{}:
				defer func() { <-sem }()
			case <-ctx.Done():
				results <- latencyResult{server: server, err: ctx.Err()}
				return
			}
			probeCtx := ctx
			if !isSameURLAuthority(server.URL, discoveryURL) {
				probeCtx = withCrossOriginRedirectGuard(ctx)
			}
			latency, err := measureSpeedTestLatency(probeCtx, client, server.URL)
			results <- latencyResult{server: server, latency: latency, err: err}
		}()
	}
	go func() {
		waitGroup.Wait()
		close(results)
	}()

	var selected *speedtest.Server
	var lowest time.Duration
	for result := range results {
		if result.err != nil {
			if firstErr == nil {
				firstErr = result.err
			}
			continue
		}
		if selected == nil || result.latency < lowest {
			selected = result.server
			lowest = result.latency
		}
	}
	if selected == nil {
		if err := ctx.Err(); err != nil {
			return nil, 0, err
		}
		if firstErr != nil {
			return nil, 0, firstErr
		}
		return nil, 0, speedtest.ErrServerNotFound
	}
	return selected, lowest, nil
}

func measureSpeedTestLatency(ctx context.Context, client *http.Client, uploadURL string) (time.Duration, error) {
	latencyURL, err := deriveSpeedTestLatencyURL(uploadURL)
	if err != nil {
		return 0, err
	}
	for attempt := 0; attempt < 2; attempt++ {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, latencyURL, nil)
		if err != nil {
			return 0, err
		}
		req.Header.Set("User-Agent", speedTestBrowserUserAgent)
		started := time.Now()
		resp, err := client.Do(req)
		elapsed := time.Since(started)
		if err != nil {
			return 0, err
		}
		_, copyErr := io.Copy(io.Discard, io.LimitReader(resp.Body, speedTestMaxControlDrainBytes))
		closeErr := resp.Body.Close()
		if statusErr := requireSuccessfulStatus(resp); statusErr != nil {
			return 0, statusErr
		}
		if copyErr != nil {
			return 0, copyErr
		}
		if closeErr != nil {
			return 0, closeErr
		}
		if attempt == 1 {
			return elapsed, nil
		}
	}
	return 0, errors.New("latency measurement did not run")
}

func deriveSpeedTestLatencyURL(uploadURL string) (string, error) {
	parsed, err := url.Parse(uploadURL)
	if err != nil {
		return "", err
	}
	if parsed.Host == "" {
		return "", errors.New("upload URL has no host")
	}
	parsed.Path = path.Dir(parsed.Path)
	return parsed.JoinPath("latency.txt").String(), nil
}

func deriveSpeedTestDownloadURL(uploadURL string, imageSize int) (string, error) {
	parsed, err := url.Parse(uploadURL)
	if err != nil {
		return "", err
	}
	if parsed.Host == "" || imageSize <= 0 {
		return "", errors.New("invalid upload URL or image size")
	}
	parsed.Path = path.Dir(parsed.Path)
	return parsed.JoinPath(fmt.Sprintf("random%dx%d.jpg", imageSize, imageSize)).String(), nil
}

func isBenignTransferError(err error) bool {
	if err == nil {
		return true
	}
	if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
		return true
	}
	msg := err.Error()
	return strings.Contains(msg, "context canceled") || strings.Contains(msg, "deadline exceeded")
}

func uploadChunkBytesForAttempt(attempt int, maxPayloadBytes int64) int64 {
	if maxPayloadBytes <= 0 {
		return maxPayloadBytes
	}
	switch attempt {
	case 0:
		return min(speedTestUploadInitialChunkBytes, maxPayloadBytes)
	case 1:
		return min(speedTestUploadMediumChunkBytes, maxPayloadBytes)
	default:
		return maxPayloadBytes
	}
}

func runTransferPhase(
	ctx context.Context,
	client *http.Client,
	stage string,
	duration time.Duration,
	connections int,
	request func(context.Context, int, *atomic.Int64, *atomic.Int64) error,
	progress func(rate int64, transferred int64),
) (int64, int64, error) {
	if connections <= 0 {
		return 0, 0, errors.New("speed-test connections must be positive")
	}
	phaseCtx, cancel := context.WithTimeout(ctx, duration)
	defer cancel()
	started := time.Now()
	var transferred atomic.Int64
	var completedRequests atomic.Int64
	var (
		softErrMu sync.Mutex
		softErr   error
	)
	recordSoftErr := func(err error) {
		softErrMu.Lock()
		if softErr == nil {
			softErr = err
		}
		softErrMu.Unlock()
	}
	getSoftErr := func() error {
		softErrMu.Lock()
		defer softErrMu.Unlock()
		return softErr
	}
	errorChannel := make(chan error, 1)
	var waitGroup sync.WaitGroup

	for worker := 0; worker < connections; worker++ {
		waitGroup.Add(1)
		go func() {
			defer waitGroup.Done()
			for attempt := 0; phaseCtx.Err() == nil; attempt++ {
				if err := request(phaseCtx, attempt, &transferred, &completedRequests); err != nil {
					if phaseCtx.Err() != nil {
						return
					}
					if errors.Is(err, io.EOF) {
						// Do not abort sibling workers on a single worker's EOF; if
						// other workers make verified progress the phase succeeds,
						// otherwise the recorded EOF fails the phase once all workers exit.
						recordSoftErr(err)
						return
					}
					select {
					case errorChannel <- err:
						cancel()
					default:
					}
					return
				}
			}
		}()
	}
	done := make(chan struct{})
	go func() {
		waitGroup.Wait()
		close(done)
	}()

	ticker := time.NewTicker(speedTestSampleInterval)
	defer ticker.Stop()
	for {
		select {
		case err := <-errorChannel:
			<-done
			total := transferred.Load()
			rate := calculateSpeedTestRate(total, time.Since(started))
			if stage == SpeedTestStageUpload && completedRequests.Load() == 0 {
				return 0, 0, err
			}
			return rate, total, err
		case <-ticker.C:
			if stage == SpeedTestStageUpload && completedRequests.Load() == 0 {
				continue
			}
			total := transferred.Load()
			progress(calculateSpeedTestRate(total, time.Since(started)), total)
		case <-done:
			total := transferred.Load()
			rate := calculateSpeedTestRate(total, time.Since(started))
			select {
			case err := <-errorChannel:
				if stage == SpeedTestStageUpload && completedRequests.Load() == 0 {
					return 0, 0, err
				}
				return rate, total, err
			default:
			}
			if err := ctx.Err(); err != nil {
				if stage == SpeedTestStageUpload && completedRequests.Load() == 0 {
					return 0, 0, err
				}
				return rate, total, err
			}
			if stage == SpeedTestStageUpload && completedRequests.Load() == 0 {
				if err := getSoftErr(); err != nil {
					return 0, 0, err
				}
				return 0, 0, errors.New("upload speed test received no HTTP response")
			}
			if total == 0 {
				if err := getSoftErr(); err != nil {
					return 0, 0, err
				}
				if err := phaseCtx.Err(); err != nil {
					return rate, total, err
				}
				return rate, total, fmt.Errorf("%s speed test transferred no data", stage)
			}
			progress(rate, total)
			return rate, total, nil
		}
	}
}

func downloadSpeedTestPayload(
	ctx context.Context,
	client *http.Client,
	downloadURL string,
	transferred *atomic.Int64,
) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, downloadURL, nil)
	if err != nil {
		return err
	}
	req.Header.Set("User-Agent", speedTestBrowserUserAgent)
	if req.URL != nil && strings.Contains(strings.ToLower(req.URL.Host), "cloudflare.com") {
		req.Header.Set("Referer", "https://speed.cloudflare.com/")
	}
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if err := requireSuccessfulStatus(resp); err != nil {
		return err
	}
	_, err = io.Copy(io.Discard, &countingReader{reader: resp.Body, total: transferred})
	return err
}

func uploadSpeedTestPayload(
	ctx context.Context,
	client *http.Client,
	uploadURL string,
	payloadBytes int64,
	transferred *atomic.Int64,
	completedRequests *atomic.Int64,
) error {
	if payloadBytes <= 0 {
		return errors.New("upload payload size must be positive")
	}
	body := &countingReader{
		reader: io.LimitReader(zeroReader{}, payloadBytes),
		total:  transferred,
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, uploadURL, io.NopCloser(body))
	if err != nil {
		return err
	}
	req.ContentLength = payloadBytes
	req.Header.Set("Content-Type", "application/octet-stream")
	req.Header.Set("User-Agent", speedTestBrowserUserAgent)
	if req.URL != nil && strings.Contains(strings.ToLower(req.URL.Host), "cloudflare.com") {
		req.Header.Set("Origin", "https://speed.cloudflare.com")
		req.Header.Set("Referer", "https://speed.cloudflare.com/")
	}
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if err := requireSuccessfulStatus(resp); err != nil {
		return err
	}
	if completedRequests != nil {
		completedRequests.Add(1)
	}
	_, err = io.Copy(io.Discard, io.LimitReader(resp.Body, speedTestMaxControlDrainBytes))
	return err
}

func runSimpleDownload(
	ctx context.Context,
	client *http.Client,
	downloadURL string,
	timeout time.Duration,
	progress speedTestProgressFunc,
) (int64, int64, error) {
	downloadCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	req, err := http.NewRequestWithContext(downloadCtx, http.MethodGet, downloadURL, nil)
	if err != nil {
		return 0, 0, err
	}
	req.Header.Set("User-Agent", speedTestBrowserUserAgent)
	if req.URL != nil && strings.Contains(strings.ToLower(req.URL.Host), "cloudflare.com") {
		req.Header.Set("Referer", "https://speed.cloudflare.com/")
	}
	started := time.Now()
	resp, err := client.Do(req)
	if err != nil {
		downloadErr := downloadCtx.Err()
		return 0, 0, simpleDownloadResultError(ctx.Err(), downloadErr, err, 0)
	}
	defer resp.Body.Close()
	if err := requireSuccessfulStatus(resp); err != nil {
		return 0, 0, err
	}

	var transferred atomic.Int64
	done := make(chan error, 1)
	go func() {
		_, copyErr := io.Copy(io.Discard, &countingReader{reader: resp.Body, total: &transferred})
		done <- copyErr
	}()
	finish := func(copyErr error) (int64, int64, error) {
		downloadErr := downloadCtx.Err()
		callerErr := ctx.Err()
		total := transferred.Load()
		rate := calculateSpeedTestRate(total, time.Since(started))
		progress(speedTestProgress{
			stage:                 SpeedTestStageDownload,
			downloadBitsPerSecond: rate,
			downloadBytes:         total,
		})
		return rate, total, simpleDownloadResultError(callerErr, downloadErr, copyErr, total)
	}
	ticker := time.NewTicker(speedTestSampleInterval)
	defer ticker.Stop()
	for {
		select {
		case copyErr := <-done:
			return finish(copyErr)
		case <-ticker.C:
			total := transferred.Load()
			progress(speedTestProgress{
				stage:                 SpeedTestStageDownload,
				downloadBitsPerSecond: calculateSpeedTestRate(total, time.Since(started)),
				downloadBytes:         total,
			})
		case <-downloadCtx.Done():
			_ = resp.Body.Close()
			return finish(<-done)
		}
	}
}

// Cancellation-driven closure can surface a transport error such as
// net.ErrClosed. Use the context outcome regardless of which select arm won.
func simpleDownloadResultError(callerErr, downloadErr, transferErr error, total int64) error {
	if callerErr != nil {
		return callerErr
	}
	if downloadErr != nil {
		if total > 0 && errors.Is(downloadErr, context.DeadlineExceeded) {
			return nil
		}
		return downloadErr
	}
	if transferErr != nil {
		return transferErr
	}
	if total == 0 {
		return errors.New("simple download transferred no data")
	}
	return nil
}

// Sample the same server through the same test outbound during a transfer. A
// rejected, slow or unsupported probe does not turn the throughput test into an error.
func watchLoadedLatency(ctx context.Context, client *http.Client, enabled bool, endpoint, method string) func() int64 {
	if !enabled || endpoint == "" {
		return func() int64 { return 0 }
	}
	probeCtx, stop := context.WithCancel(ctx)
	result := make(chan int64, 1)
	go func() {
		ticker := time.NewTicker(450 * time.Millisecond)
		defer ticker.Stop()
		var samples []int64
		for attempt := 0; attempt < 16; attempt++ {
			select {
			case <-probeCtx.Done():
				attempt = 16
			case <-ticker.C:
				if latency := sampleLoadedLatency(probeCtx, client, endpoint, method); latency > 0 {
					samples = append(samples, latency)
				}
			}
		}
		var median int64
		if len(samples) > 0 {
			slices.Sort(samples)
			median = samples[len(samples)/2]
		}
		result <- median
	}()
	return func() int64 {
		stop()
		return <-result
	}
}

func sampleLoadedLatency(ctx context.Context, client *http.Client, endpoint, method string) int64 {
	ctx, cancel := context.WithTimeout(ctx, 850*time.Millisecond)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, method, endpoint, nil)
	if err != nil {
		return 0
	}
	req.Header.Set("User-Agent", speedTestBrowserUserAgent)
	if req.URL.Hostname() == "speed.cloudflare.com" {
		req.Header.Set("Referer", "https://speed.cloudflare.com/")
	}
	started := time.Now()
	response, err := client.Do(req)
	elapsed := time.Since(started)
	if err != nil {
		return 0
	}
	defer response.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 4096))
	if requireSuccessfulStatus(response) != nil {
		return 0
	}
	return max(1, elapsed.Milliseconds())
}

func calculateSpeedTestRate(transferred int64, elapsed time.Duration) int64 {
	if transferred <= 0 || elapsed <= 0 {
		return 0
	}
	return int64(float64(transferred*8) / elapsed.Seconds())
}

func requireSuccessfulStatus(response *http.Response) error {
	if response.StatusCode >= http.StatusOK && response.StatusCode < http.StatusMultipleChoices {
		return nil
	}
	return fmt.Errorf("unexpected HTTP status %s", response.Status)
}

type countingReader struct {
	reader io.Reader
	total  *atomic.Int64
}

func (r *countingReader) Read(buffer []byte) (int, error) {
	read, err := r.reader.Read(buffer)
	if read > 0 {
		r.total.Add(int64(read))
	}
	return read, err
}

type zeroReader struct{}

func (zeroReader) Read(buffer []byte) (int, error) {
	for index := range buffer {
		buffer[index] = 0xAA
	}
	return len(buffer), nil
}
