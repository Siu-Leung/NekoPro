package libcore

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/tls"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"libcore/ech"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	geosites "github.com/sagernet/sing-box/common/geosite"
)

func TestConcurrentBoxInstancesPlatformInterfaceNoRace(t *testing.T) {
	const minimalCfg = `{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"direct"}]}`
	mainBox, err := NewSingBoxInstance(minimalCfg, nil)
	if err != nil {
		t.Fatalf("NewSingBoxInstance: %v", err)
	}
	defer mainBox.Close()
	if err := mainBox.Start(); err != nil {
		t.Fatalf("mainBox.Start: %v", err)
	}

	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			tb, err := NewTestSingBoxInstance(minimalCfg, nil)
			if err != nil {
				t.Errorf("NewTestSingBoxInstance: %v", err)
				return
			}
			if err := tb.Start(); err != nil {
				t.Errorf("tb.Start: %v", err)
			}
			_ = tb.Close()
		}()
	}
	wg.Wait()
}

func TestUrlTestNormalizesZeroTimeoutAndSynchronizesWithBoxClose(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		time.Sleep(2 * time.Millisecond)
		w.WriteHeader(http.StatusNoContent)
	}))
	defer srv.Close()

	mainInstanceAccess.Lock()
	prevMain := mainInstance
	mainInstance = nil
	mainInstanceAccess.Unlock()
	t.Cleanup(func() {
		mainInstanceAccess.Lock()
		mainInstance = prevMain
		mainInstanceAccess.Unlock()
	})

	// 1. timeout <= 0 must normalize to 5000ms BEFORE passing into speedtest.UrlTest!
	for _, rawTimeout := range []int32{0, -100} {
		latency, err := UrlTest(nil, srv.URL, rawTimeout)
		if err != nil || latency <= 0 {
			t.Fatalf("UrlTest(timeout=%d) = (%d, %v), want positive latency and nil err", rawTimeout, latency, err)
		}
	}

	// 2. Concurrent UrlTest(nil, ...) + SetAsMain() + Close() must be completely race-free.
	const directProxyCfg = `{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"proxy"}]}`
	var wg sync.WaitGroup
	for round := 0; round < 6; round++ {
		inst, err := NewTestSingBoxInstance(directProxyCfg, nil)
		if err != nil {
			t.Fatalf("NewTestSingBoxInstance: %v", err)
		}
		if err := inst.Start(); err != nil {
			t.Fatalf("inst.Start: %v", err)
		}
		inst.SetAsMain()

		wg.Add(2)
		go func() {
			defer wg.Done()
			_, _ = UrlTest(nil, srv.URL, 500)
		}()
		go func(b *BoxInstance) {
			defer wg.Done()
			time.Sleep(2 * time.Millisecond)
			_ = b.Close()
		}(inst)
		wg.Wait()
	}
}

func TestSpeedTestSessionRunRecoversPanicAndUnblocksClose(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	session := &SpeedTestSession{
		result: SpeedTestResult{
			ProfileKey: "panic-node",
			Mode:       SpeedTestModeDownloadUpload,
			Stage:      SpeedTestStageDownload,
		},
		ctx:     ctx,
		cancel:  cancel,
		done:    make(chan struct{}),
		started: true,
		runOverride: func() (*speedTestOutcome, error) {
			panic("simulated unexpected speedtest worker panic")
		},
	}
	go session.run()

	if err := session.Close(); err != nil {
		t.Fatalf("Close: %v", err)
	}
	res := session.GetResult()
	if !res.Done || res.Stage != SpeedTestStageError || res.FailureStage != SpeedTestStageDownload {
		t.Fatalf("unexpected panic result: %+v", res)
	}
	if !strings.Contains(res.Error, "simulated unexpected speedtest worker panic") {
		t.Fatalf("expected recovered panic message, got %q", res.Error)
	}
}

func TestSpeedTestSimpleDownloadURLValidatedInAllModesAndCloudflareFallbackPreservesPartialResults(t *testing.T) {
	if _, err := newSpeedTestConfig(SpeedTestModeDownloadUpload, 1000, "", "", "ftp://bad.example/down"); err == nil {
		t.Fatal("expected invalid simpleDownloadURL to be rejected even in download_upload mode")
	}

	// Simulate Ookla failing with 403 -> Cloudflare fallback succeeding on latency + download, then failing on upload.
	cfSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/ookla":
			w.WriteHeader(http.StatusForbidden)
		case "/cf-latency":
			w.WriteHeader(http.StatusOK)
		case "/cf-down":
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(strings.Repeat("D", 8192)))
		case "/cf-up":
			w.WriteHeader(http.StatusBadGateway)
		default:
			http.NotFound(w, r)
		}
	}))
	defer cfSrv.Close()

	cfg, err := newSpeedTestConfig(SpeedTestModeDownloadUpload, 1000, DefaultSpeedTestServerListURL, cfSrv.URL+"/ookla", cfSrv.URL+"/cf-down")
	if err != nil {
		t.Fatal(err)
	}
	cfg.connections = 2
	cfg.uploadPayloadBytes = 1024
	cfg.cloudflareLatencyURL = cfSrv.URL + "/cf-latency"
	cfg.cloudflareUploadURL = cfSrv.URL + "/cf-up"
	cfg.usingProxyOutbound = true // route all hosts (including www.speedtest.net) into our mock dialer

	srvAddr := cfSrv.Listener.Addr().String()
	mockDialer := func(ctx context.Context, network, _ string) (net.Conn, error) {
		return (&net.Dialer{}).DialContext(ctx, "tcp", srvAddr)
	}

	outcome, err := executeSpeedTest(context.Background(), cfg, mockDialer, func(speedTestProgress) {})
	if err == nil || !strings.Contains(err.Error(), "502 Bad Gateway") {
		t.Fatalf("expected Cloudflare upload 502 error instead of stale Ookla error, got %v", err)
	}
	if outcome == nil || outcome.server == nil || outcome.server.ID != "cloudflare" {
		t.Fatalf("expected Cloudflare server metadata preserved, got %+v", outcome)
	}
	if outcome.downloadBytes == 0 || outcome.downloadBitsPerSecond == 0 || outcome.latencyMs <= 0 {
		t.Fatalf("expected partial Cloudflare download & latency preserved, got %+v", outcome)
	}
}

func TestECHClientConfigHandlesNilAndTypedNilLocalDNSTransport(t *testing.T) {
	prev := gLocalDNSTransport.Swap(nil)
	t.Cleanup(func() {
		gLocalDNSTransport.Store(prev)
	})

	if got := currentLocalDNSTransport(); got != nil {
		t.Fatalf("currentLocalDNSTransport() = %#v, want untyped nil", got)
	}

	clientSide, serverSide := net.Pipe()
	defer clientSide.Close()
	defer serverSide.Close()

	var typedNil *platformLocalDNSTransport
	echCfg := ech.NewECHClientConfig("ech.example.com", &tls.Config{InsecureSkipVerify: true}, typedNil)
	tlsConn, err := echCfg.Client(context.Background(), clientSide)
	if err != nil || tlsConn == nil {
		t.Fatalf("echCfg.Client with typed-nil DNSTransport = (%v, %v), want graceful fallback without panic", tlsConn, err)
	}
}

func TestPinnedSHA256VerifiesLeafOnlyAndNormalizesHex(t *testing.T) {
	leafRaw := []byte("leaf-certificate-der-bytes")
	interRaw := []byte("intermediate-ca-certificate-der-bytes")
	leafSum := sha256.Sum256(leafRaw)
	interSum := sha256.Sum256(interRaw)

	// Format leaf digest in uppercase with colons to test normalization.
	upperHex := strings.ToUpper(hex.EncodeToString(leafSum[:]))
	var colonHex strings.Builder
	for i := 0; i < len(upperHex); i += 2 {
		if i > 0 {
			colonHex.WriteByte(':')
		}
		colonHex.WriteString(upperHex[i : i+2])
	}

	c := NewHttpClient().(*httpClient)
	c.PinnedSHA256("  " + colonHex.String() + " ")

	if err := c.tls.VerifyPeerCertificate(nil, nil); err == nil {
		t.Fatal("expected empty rawCerts to be rejected")
	}
	if err := c.tls.VerifyPeerCertificate([][]byte{leafRaw, interRaw}, nil); err != nil {
		t.Fatalf("expected matching leaf certificate to succeed, got %v", err)
	}

	// Pinning intermediate sum MUST NOT match when presented as rawCerts[1] behind a different leaf!
	c.PinnedSHA256(hex.EncodeToString(interSum[:]))
	if err := c.tls.VerifyPeerCertificate([][]byte{leafRaw, interRaw}, nil); err == nil {
		t.Fatal("PinnedSHA256 matched intermediate certificate instead of leaf!")
	}
}

func TestSelectBestResolvedAddrPrefersPublicOverPoisonedPrivateAndFallsBackForLAN(t *testing.T) {
	mustAddrs := func(raw ...string) []netip.Addr {
		out := make([]netip.Addr, 0, len(raw))
		for _, s := range raw {
			out = append(out, netip.MustParseAddr(s))
		}
		return out
	}

	// 1. Split/injected private/CGNAT/FakeIP records ahead of public IP must select public IP!
	got, ok := selectBestResolvedAddr(mustAddrs("198.18.0.1", "10.0.0.1", "100.64.0.9", "1.1.1.1"))
	if !ok || got.String() != "1.1.1.1" {
		t.Fatalf("selectBestResolvedAddr(poisoned+public) = (%v, %v), want 1.1.1.1", got, ok)
	}

	// 2. Genuine LAN / Tailscale domain returning only RFC1918 or CGNAT falls back cleanly.
	gotLAN, ok := selectBestResolvedAddr(mustAddrs("192.168.50.10"))
	if !ok || gotLAN.String() != "192.168.50.10" {
		t.Fatalf("selectBestResolvedAddr(LAN) = (%v, %v), want 192.168.50.10", gotLAN, ok)
	}
	gotTailscale, ok := selectBestResolvedAddr(mustAddrs("100.100.100.100"))
	if !ok || gotTailscale.String() != "100.100.100.100" {
		t.Fatalf("selectBestResolvedAddr(Tailscale) = (%v, %v), want 100.100.100.100", gotTailscale, ok)
	}

	// 3. Always-unusable records (FakeIP, loopback, link-local, ULA on DNS) are rejected,
	// while literal IPv6 ULA is permitted via isUsableLiteralAddr.
	if _, ok := selectBestResolvedAddr(mustAddrs("198.18.0.1", "127.0.0.1", "fc00::1")); ok {
		t.Fatal("expected FakeIP/loopback/DNS-ULA to be rejected")
	}
	if !isUsableLiteralAddr(netip.MustParseAddr("fd7a:115c:a1e0::1")) {
		t.Fatal("expected literal Tailscale IPv6 ULA to be accepted")
	}
}

func TestDialTimeResolvedIPGuardBlocksRebindingOnCrossOriginRedirectsAndSpeedTest(t *testing.T) {
	var targetHits atomic.Int32
	localTarget := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		targetHits.Add(1)
		_, _ = w.Write([]byte("secret-admin-panel"))
	}))
	defer localTarget.Close()
	_, targetPort, err := net.SplitHostPort(localTarget.Listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}

	// Public server redirecting cross-origin to rebind.attacker.example:<targetPort>.
	redirector := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "http://rebind.attacker.example:"+targetPort+"/secret", http.StatusFound)
	}))
	defer redirector.Close()

	// Home LAN server redirecting same-authority on nas.home.arpa:<lanPort>.
	var lanServer *httptest.Server
	lanServer = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, lanPort, _ := net.SplitHostPort(lanServer.Listener.Addr().String())
		if r.URL.Path == "/start" {
			http.Redirect(w, r, "http://nas.home.arpa:"+lanPort+"/sub", http.StatusFound)
			return
		}
		_, _ = w.Write([]byte("lan-subscription-ok"))
	}))
	defer lanServer.Close()
	_, lanPort, _ := net.SplitHostPort(lanServer.Listener.Addr().String())

	prevLookup := lookupIPAddrFunc
	lookupIPAddrFunc = func(ctx context.Context, host string) ([]net.IPAddr, error) {
		switch host {
		case "rebind.attacker.example":
			return []net.IPAddr{{IP: net.ParseIP("127.0.0.1")}}, nil
		case "rebind-cgnat.attacker.example":
			return []net.IPAddr{{IP: net.ParseIP("100.64.0.1")}}, nil
		case "rebind-fakeip.attacker.example":
			return []net.IPAddr{{IP: net.ParseIP("198.18.0.1")}}, nil
		case "nas.home.arpa":
			return []net.IPAddr{{IP: net.ParseIP("127.0.0.1")}}, nil
		default:
			return prevLookup(ctx, host)
		}
	}
	t.Cleanup(func() {
		lookupIPAddrFunc = prevLookup
	})

	// 1. Cross-origin redirect to domain resolving to 127.0.0.1 MUST be blocked before connecting!
	client := NewHttpClient()
	defer client.Close()
	req := client.NewRequest()
	if err := req.SetURL(redirector.URL); err != nil {
		t.Fatal(err)
	}
	if resp, err := req.Execute(); err == nil || resp != nil || !errors.Is(err, errUnsafeRedirect) {
		t.Fatalf("expected errUnsafeRedirect on DNS-rebinding redirect, got resp=%v err=%v", resp, err)
	}
	if targetHits.Load() != 0 {
		t.Fatalf("DNS-rebinding redirect leaked %d connection(s) to local target", targetHits.Load())
	}

	// 2. First-hop + same-authority redirect on home LAN host resolves via local dialer cleanly!
	// Override DialContext's underlying resolver test by connecting directly to 127.0.0.1:<lanPort> when nas.home.arpa is dialed on first hop.
	lanClient := NewHttpClient().(*httpClient)
	defer lanClient.Close()
	lanClient.h1h2Transport.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
		if !requiresPublicDialAddr(ctx) && strings.HasPrefix(addr, "nas.home.arpa:") {
			addr = "127.0.0.1:" + lanPort
		}
		return dialDirectGuarded(ctx, &net.Dialer{Timeout: 2 * time.Second}, network, addr)
	}
	lanReq := lanClient.NewRequest()
	if err := lanReq.SetURL("http://nas.home.arpa:" + lanPort + "/start"); err != nil {
		t.Fatal(err)
	}
	lanResp, err := lanReq.Execute()
	if err != nil {
		t.Fatalf("expected home LAN subscription with same-authority redirect to succeed, got %v", err)
	}
	lanBody, err := lanResp.GetContent()
	if err != nil || string(lanBody) != "lan-subscription-ok" {
		t.Fatalf("LAN body = (%q, %v)", string(lanBody), err)
	}

	// 3. SpeedTest discovery candidate resolving to 127.0.0.1 / CGNAT / FakeIP must be blocked before dialing!
	directorySrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/xml")
		_, _ = fmt.Fprintf(w, `<?xml version="1.0"?><settings><servers><server url="http://rebind.attacker.example:%s/speedtest/upload.php" id="1" name="Evil" country="XX" sponsor="Evil" /></servers></settings>`, targetPort)
	}))
	defer directorySrv.Close()

	stCfg, err := newSpeedTestConfig(SpeedTestModeDownload, 1000, directorySrv.URL+"/servers", directorySrv.URL+"/servers", directorySrv.URL+"/simple")
	if err != nil {
		t.Fatal(err)
	}
	var speedTestRebindDials atomic.Int32
	_, err = executeSpeedTest(context.Background(), stCfg, func(ctx context.Context, network, address string) (net.Conn, error) {
		if address == "127.0.0.1:"+targetPort {
			speedTestRebindDials.Add(1)
		}
		return (&net.Dialer{}).DialContext(ctx, network, address)
	}, func(speedTestProgress) {})
	if err == nil || !errors.Is(err, errUnsafeRedirect) {
		t.Fatalf("expected speedtest rebinding candidate to fail with errUnsafeRedirect, got %v", err)
	}
	if speedTestRebindDials.Load() != 0 || targetHits.Load() != 0 {
		t.Fatalf("speedtest rebinding candidate connected to local target (dials=%d hits=%d)", speedTestRebindDials.Load(), targetHits.Load())
	}
}

func TestDownloadGeoAssetVerifiesSHA256WritesCustomVersionAndPreservesExistingOnFailure(t *testing.T) {
	extDir := t.TempDir()
	intDir := t.TempDir()
	prevExt, prevInt := externalAssetsPath, internalAssetsPath
	externalAssetsPath = extDir
	internalAssetsPath = intDir
	t.Cleanup(func() {
		ResetGeositeCache()
		externalAssetsPath = prevExt
		internalAssetsPath = prevInt
	})

	// Seed an existing valid geosite.db with "old.cn".
	writeTestGeositeDB(t, extDir, map[string][]geosites.Item{
		"cn": {{Type: geosites.RuleTypeDomainSuffix, Value: "old.cn"}},
	})
	existingBytes, err := os.ReadFile(filepath.Join(extDir, geositeDat))
	if err != nil {
		t.Fatal(err)
	}

	// Build a new valid geosite.db payload in memory.
	var newBuf bytes.Buffer
	if err := geosites.Write(&newBuf, map[string][]geosites.Item{
		"cn": {{Type: geosites.RuleTypeDomainSuffix, Value: "updated.cn"}},
	}); err != nil {
		t.Fatal(err)
	}
	newPayload := newBuf.Bytes()
	realSum := sha256.Sum256(newPayload)

	var serveBadChecksum atomic.Bool
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/geosite.db":
			_, _ = w.Write(newPayload)
		case "/geosite.db.sha256sum":
			if serveBadChecksum.Load() {
				_, _ = w.Write([]byte(strings.Repeat("0", 64) + "  geosite.db\n"))
				return
			}
			_, _ = fmt.Fprintf(w, "%s  geosite.db\n", hex.EncodeToString(realSum[:]))
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()

	// 1. Mismatched .sha256sum must fail and preserve existing geosite.db untouched!
	serveBadChecksum.Store(true)
	if _, err := downloadGeoAsset(geositeDat, srv.URL+"/geosite.db", 0, 1, validateGeoSiteFile, nil); err == nil || !strings.Contains(err.Error(), "checksum mismatch") {
		t.Fatalf("expected sha256 checksum mismatch error, got %v", err)
	}
	afterFail, err := os.ReadFile(filepath.Join(extDir, geositeDat))
	if err != nil || !bytes.Equal(afterFail, existingBytes) {
		t.Fatal("failed geo asset update clobbered existing geosite.db")
	}

	// 2. Valid .sha256sum atomically swaps geosite.db, creates .assets.lock, and writes "Custom" to geosite.version.txt!
	serveBadChecksum.Store(false)
	summary, err := downloadGeoAsset(geositeDat, srv.URL+"/geosite.db", 0, 1, validateGeoSiteFile, ResetGeositeCache)
	if err != nil {
		t.Fatalf("downloadGeoAsset valid failed: %v", err)
	}
	if !strings.HasPrefix(summary, "geosite.db:") {
		t.Fatalf("unexpected summary: %q", summary)
	}
	verBytes, err := os.ReadFile(filepath.Join(extDir, geositeVersion))
	if err != nil || string(verBytes) != customAssetVersionMarker {
		t.Fatalf("geosite.version.txt = (%q, %v), want %q", string(verBytes), err, customAssetVersionMarker)
	}
	if _, err := os.Stat(filepath.Join(intDir, assetsLockFileName)); err != nil {
		t.Fatalf("expected %s lock file in internalAssetsPath: %v", assetsLockFileName, err)
	}
	rules, err := getGeoSiteRules("cn")
	if err != nil || len(rules) != 1 || rules[0].DefaultOptions.DomainSuffix[0] != "updated.cn" {
		t.Fatalf("updated geosite rules = (%+v, %v)", rules, err)
	}
}

func TestExtractZipToDirAtomicPreservesExistingDashboardOnFailureAndSwapsOnSuccess(t *testing.T) {
	parentDir := t.TempDir()
	dstDir := filepath.Join(parentDir, "yacd")
	if err := os.MkdirAll(dstDir, 0o755); err != nil {
		t.Fatal(err)
	}
	const oldHTML = "<!DOCTYPE html><title>ExistingYacd</title>"
	if err := os.WriteFile(filepath.Join(dstDir, "index.html"), []byte(oldHTML), 0o644); err != nil {
		t.Fatal(err)
	}

	// 1. Corrupt archive must leave existing dstDir intact.
	if err := extractZipToDirAtomic(strings.NewReader("corrupt-zip-bytes"), parentDir, dstDir, "Yacd-*"); err == nil {
		t.Fatal("expected corrupt zip error")
	}
	got, err := os.ReadFile(filepath.Join(dstDir, "index.html"))
	if err != nil || string(got) != oldHTML {
		t.Fatalf("corrupt zip clobbered existing yacd: (%q, %v)", string(got), err)
	}

	// 2. Valid archive extracts into staging dir and atomically replaces dstDir.
	var validZip bytes.Buffer
	zw := zip.NewWriter(&validZip)
	fw, err := zw.Create("Yacd-meta-gh-pages/index.html")
	if err != nil {
		t.Fatal(err)
	}
	_, _ = io.WriteString(fw, "<!DOCTYPE html><title>FreshYacd</title>")
	if err := zw.Close(); err != nil {
		t.Fatal(err)
	}

	if err := extractZipToDirAtomic(bytes.NewReader(validZip.Bytes()), parentDir, dstDir, "Yacd-*"); err != nil {
		t.Fatalf("extractZipToDirAtomic valid failed: %v", err)
	}
	got, err = os.ReadFile(filepath.Join(dstDir, "index.html"))
	if err != nil || !strings.Contains(string(got), "FreshYacd") {
		t.Fatalf("swapped yacd index.html = (%q, %v)", string(got), err)
	}
}
