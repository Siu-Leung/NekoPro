package libcore

import (
	"archive/zip"
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/ulikunitz/xz"
	"golang.org/x/sys/unix"
)

func TestStunTestInvalidServerReturnsStructuredResult(t *testing.T) {
	res := StunTest("not-a-valid-host-port")
	if res == nil {
		t.Fatal("StunTest returned nil")
	}
	if res.Success {
		t.Fatalf("expected Success=false for invalid server, got %+v", res)
	}
	if res.Text == "" {
		t.Fatal("expected non-empty diagnostic text for failed StunTest")
	}
}

func TestTrySocks5AndForceSocks5BlockSSRFOnCrossOriginRedirect(t *testing.T) {
	// Start a dummy TCP listener pretending to be a local SOCKS5 proxy and assert
	// it is NEVER contacted when a cross-origin redirect targets private/rebound hosts.
	var socksHits atomic.Int32
	socksLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer socksLn.Close()
	socksPort := int32(socksLn.Addr().(*net.TCPAddr).Port)
	go func() {
		for {
			c, acceptErr := socksLn.Accept()
			if acceptErr != nil {
				return
			}
			socksHits.Add(1)
			_ = c.Close()
		}
	}()

	var osDnsLookups atomic.Int32
	prevLookup := lookupIPAddrFunc
	lookupIPAddrFunc = func(ctx context.Context, host string) ([]net.IPAddr, error) {
		osDnsLookups.Add(1)
		switch host {
		case "rebind-direct.attacker.example":
			return []net.IPAddr{{IP: net.ParseIP("127.0.0.1")}}, nil
		default:
			return nil, errors.New("OS DNS must not be called on SOCKS5 hop")
		}
	}
	t.Cleanup(func() { lookupIPAddrFunc = prevLookup })

	guardedCtx := withCrossOriginRedirectGuard(context.Background())

	for _, force := range []bool{false, true} {
		mode := "TrySocks5"
		if force {
			mode = "ForceSocks5"
		}
		client := NewHttpClient().(*httpClient)
		if force {
			client.ForceSocks5(socksPort)
		} else {
			client.TrySocks5(socksPort)
		}
		defer client.Close()

		for _, target := range []string{
			"localhost:9090",
			"foo.local:443",
			"127.0.0.1:9090",
			"192.168.1.1:80",
			"198.18.0.1:443",
			"[::1]:9090",
		} {
			if conn, dialErr := client.h1h2Transport.DialContext(guardedCtx, "tcp", target); dialErr == nil || !errors.Is(dialErr, errUnsafeRedirect) {
				if conn != nil {
					_ = conn.Close()
				}
				t.Fatalf("%s target %q: expected errUnsafeRedirect, got conn=%v err=%v", mode, target, conn, dialErr)
			}
		}
	}

	if hits := socksHits.Load(); hits != 0 {
		t.Fatalf("SOCKS5 listener received %d connection(s) for blocked SSRF literal targets", hits)
	}
	if calls := osDnsLookups.Load(); calls != 0 {
		t.Fatalf("expected 0 OS DNS lookups for blocked literal targets, got %d", calls)
	}

	// Cross-origin public domain redirects (e.g. GitHub Releases -> objects.githubusercontent.com)
	// over ForceSocks5 must pass the domain directly to SOCKS5 without calling OS DNS.
	client := NewHttpClient().(*httpClient)
	client.ForceSocks5(socksPort)
	defer client.Close()
	_, dialErr := client.h1h2Transport.DialContext(guardedCtx, "tcp", "objects.githubusercontent.com:443")
	if dialErr == nil || !errors.Is(dialErr, errFailConnectSocks5) {
		t.Fatalf("expected ForceSocks5 to dial SOCKS5 listener (and fail handshake on dummy listener), got %v", dialErr)
	}
	if calls := osDnsLookups.Load(); calls != 0 {
		t.Fatalf("ForceSocks5 leaked OS DNS on cross-origin public domain redirect (%d calls)", calls)
	}
	if hits := socksHits.Load(); hits != 1 {
		t.Fatalf("expected ForceSocks5 to contact SOCKS5 listener once for public domain, got %d", hits)
	}

	// When TrySocks5 falls back to direct (SOCKS5 listener closes immediately), direct fallback
	// must still enforce OS DNS resolution + private IP blocking against DNS rebinding.
	tryClient := NewHttpClient().(*httpClient)
	tryClient.TrySocks5(socksPort)
	defer tryClient.Close()
	if _, err := tryClient.h1h2Transport.DialContext(guardedCtx, "tcp", "rebind-direct.attacker.example:443"); !errors.Is(err, errUnsafeRedirect) {
		t.Fatalf("TrySocks5 direct fallback must block rebinding to 127.0.0.1, got %v", err)
	}
}

func TestHTTPClientPostUseMutationMarksTransportDirtyAndWriteToAtomic(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("hello-world"))
	}))
	defer srv.Close()

	client := NewHttpClient().(*httpClient)
	defer client.Close()

	// 1. First request marks h1h2Used = true.
	req1 := client.NewRequest()
	if err := req1.SetURL(srv.URL); err != nil {
		t.Fatal(err)
	}
	resp1, err := req1.Execute()
	if err != nil {
		t.Fatalf("req1.Execute: %v", err)
	}
	resp1.Close() // Verify HTTPResponse.Close() works cleanly and is idempotent.
	resp1.Close()

	// 2. Post-use KeepAlive() and ForceSocks5() must mark transportDirty without mutating h1h2Transport.
	client.KeepAlive()
	if !client.transportDirty || !client.keepAliveOverride {
		t.Fatal("expected KeepAlive() after h1h2Used to set transportDirty and keepAliveOverride")
	}

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	closedPort := int32(ln.Addr().(*net.TCPAddr).Port)
	_ = ln.Close()

	client.ForceSocks5(closedPort)
	if !client.transportDirty || client.dialContextOverride == nil {
		t.Fatal("expected ForceSocks5() after h1h2Used to set transportDirty and dialContextOverride")
	}
	req2 := client.NewRequest()
	if err := req2.SetURL(srv.URL); err != nil {
		t.Fatal(err)
	}
	if _, err := req2.Execute(); err == nil || !errors.Is(err, errFailConnectSocks5) {
		t.Fatalf("expected post-use ForceSocks5 to apply and fail on closed proxy, got %v", err)
	}

	// 3. WriteToWithLimit must use temp-file + rename so pre-existing file is preserved on limit error.
	targetPath := filepath.Join(t.TempDir(), "existing.dat")
	if err := os.WriteFile(targetPath, []byte("keep-me"), 0o644); err != nil {
		t.Fatal(err)
	}
	oversizedResp := &httpResponse{
		Response: &http.Response{
			StatusCode: http.StatusOK,
			Status:     "200 OK",
			Body:       io.NopCloser(strings.NewReader("0123456789")),
		},
	}
	if err := oversizedResp.WriteToWithLimit(targetPath, 5); !errors.Is(err, ErrHTTPResponseTooLarge) {
		t.Fatalf("expected ErrHTTPResponseTooLarge, got %v", err)
	}
	got, err := os.ReadFile(targetPath)
	if err != nil || string(got) != "keep-me" {
		t.Fatalf("WriteToWithLimit clobbered existing file on error: (%q, %v)", string(got), err)
	}
}

func TestSpeedTestDialerFailsClosedWithoutResolverAndIteratesAllValidatedAddrs(t *testing.T) {
	guardedCtx := withCrossOriginRedirectGuard(context.Background())

	// 1. usingProxyOutbound=true with proxyLookupHost=nil must fail closed!
	var dials atomic.Int32
	d := wrapSpeedTestDialer(func(ctx context.Context, network, address string) (net.Conn, error) {
		dials.Add(1)
		return nil, errors.New("should not dial")
	}, speedTestConfig{
		usingProxyOutbound: true,
		proxyLookupHost:    nil,
	})
	if _, err := d(guardedCtx, "tcp", "candidate.example.com:8080"); !errors.Is(err, errUnsafeRedirect) {
		t.Fatalf("expected fail-closed errUnsafeRedirect when proxyLookupHost is nil, got %v", err)
	}
	if dials.Load() != 0 {
		t.Fatalf("expected 0 dials when resolver missing, got %d", dials.Load())
	}

	// 2. When proxyLookupHost returns multiple public IPs and the first fails, dialer must try the second!
	var tried []string
	c1, c2 := net.Pipe()
	defer c1.Close()
	defer c2.Close()

	d2 := wrapSpeedTestDialer(func(ctx context.Context, network, address string) (net.Conn, error) {
		tried = append(tried, address)
		if address == "1.1.1.1:8080" {
			return nil, errors.New("first IP unreachable")
		}
		return c1, nil
	}, speedTestConfig{
		usingProxyOutbound: true,
		proxyLookupHost: func(ctx context.Context, host string) ([]netip.Addr, error) {
			return []netip.Addr{
				netip.MustParseAddr("1.1.1.1"),
				netip.MustParseAddr("8.8.8.8"),
			}, nil
		},
	})
	conn, err := d2(guardedCtx, "tcp", "dual.example.com:8080")
	if err != nil || conn == nil {
		t.Fatalf("expected fallback to second validated IP, got (%v, %v)", conn, err)
	}
	if len(tried) != 2 || tried[0] != "1.1.1.1:8080" || tried[1] != "8.8.8.8:8080" {
		t.Fatalf("tried addresses = %v, want [1.1.1.1:8080 8.8.8.8:8080]", tried)
	}
}

func TestSpeedTestSimpleDownloadCancelClosesStalledBodyAndControlDrainsCapped(t *testing.T) {
	// 1. Stalled ReadCloser that only unblocks when Close() is called.
	pr, pw := io.Pipe()
	defer pw.Close()

	stalledClient := &http.Client{
		Transport: roundTripperFunc(func(r *http.Request) (*http.Response, error) {
			return &http.Response{
				StatusCode: http.StatusOK,
				Status:     "200 OK",
				Body:       pr,
			}, nil
		}),
	}
	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(30*time.Millisecond, cancel)

	started := time.Now()
	_, _, err := runSimpleDownload(ctx, stalledClient, "http://example.invalid/down", 5*time.Second, func(speedTestProgress) {})
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("expected context.Canceled, got %v", err)
	}
	if elapsed := time.Since(started); elapsed > time.Second {
		t.Fatalf("runSimpleDownload blocked on stalled body after cancel: %v", elapsed)
	}

	// 2. Control drain in uploadSpeedTestPayload must cap reads at speedTestMaxControlDrainBytes (64 KiB).
	reader := &errorBodyCountingReader{remaining: 256 << 10}
	capClient := &http.Client{
		Transport: roundTripperFunc(func(r *http.Request) (*http.Response, error) {
			_, _ = io.Copy(io.Discard, r.Body)
			return &http.Response{
				StatusCode: http.StatusOK,
				Status:     "200 OK",
				Body:       io.NopCloser(reader),
			}, nil
		}),
	}
	var uploaded atomic.Int64
	var completed atomic.Int64
	if err := uploadSpeedTestPayload(context.Background(), capClient, "http://example.invalid/up", 1024, &uploaded, &completed); err != nil {
		t.Fatalf("uploadSpeedTestPayload: %v", err)
	}
	if completed.Load() != 1 {
		t.Fatalf("expected completedRequests=1, got %d", completed.Load())
	}
	if int64(reader.readBytes) > speedTestMaxControlDrainBytes {
		t.Fatalf("upload control drain read %d bytes, exceeded cap %d", reader.readBytes, speedTestMaxControlDrainBytes)
	}
}

func TestDupFDCloexecAndNilIntfBoxGuards(t *testing.T) {
	r, w, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	defer w.Close()

	dupFd, err := dupFDCloexec(int(r.Fd()))
	if err != nil {
		t.Fatalf("dupFDCloexec: %v", err)
	}
	defer syscall.Close(dupFd)

	flags, err := unix.FcntlInt(uintptr(dupFd), unix.F_GETFD, 0)
	if err != nil {
		t.Fatalf("F_GETFD: %v", err)
	}
	if flags&unix.FD_CLOEXEC == 0 {
		t.Fatalf("expected FD_CLOEXEC to be set on dupFd, flags=%#x", flags)
	}

	prevIntf := intfBox
	prevBg := isBgProcess
	intfBox = nil
	isBgProcess = true
	t.Cleanup(func() {
		intfBox = prevIntf
		isBgProcess = prevBg
	})

	wrapper := newBoxPlatformInterfaceWrapper(false)
	if err := wrapper.AutoDetectInterfaceControl(dupFd); err == nil {
		t.Fatal("expected error when intfBox is nil in bg process")
	}
	if st := wrapper.ReadWIFIState(context.Background()); st.SSID != "" || st.BSSID != "" {
		t.Fatalf("expected empty WIFIState when intfBox is nil, got %+v", st)
	}
}

func TestBoxInstanceLifecycleNilSafetyStartFailureAndResetAllConnections(t *testing.T) {
	// 1. Nil receiver calls must never panic.
	var nilBox *BoxInstance
	nilBox.Sleep()
	nilBox.Wake()
	nilBox.SetAsMain()
	nilBox.SetV2rayStats("proxy")
	if got := nilBox.QueryStats("proxy", "uplink"); got != 0 {
		t.Fatalf("nilBox.QueryStats = %d, want 0", got)
	}
	if nilBox.SelectOutbound("proxy") {
		t.Fatal("nilBox.SelectOutbound = true, want false")
	}
	if got := nilBox.SelectedOutboundTag(); got != "" {
		t.Fatalf("nilBox.SelectedOutboundTag = %q, want empty", got)
	}
	if err := nilBox.Start(); err == nil {
		t.Fatal("nilBox.Start expected error")
	}

	// 2. Failed Start() must NOT leave state == boxStateStarted!
	badBox := &BoxInstance{} // b.Box == nil -> Start fails
	if err := badBox.Start(); err == nil {
		t.Fatal("expected error when starting BoxInstance with nil Box")
	}
	if _, _, _, err := badBox.acquireActiveBox(); err == nil {
		t.Fatal("failed BoxInstance must not be acquirable as active")
	}
	// SetAsMain on failed or closed instance must be ignored.
	mainInstanceAccess.Lock()
	prevMain := mainInstance
	mainInstance = nil
	mainInstanceAccess.Unlock()
	t.Cleanup(func() {
		mainInstanceAccess.Lock()
		mainInstance = prevMain
		mainInstanceAccess.Unlock()
	})

	badBox.SetAsMain()
	if hasActiveMainInstance() {
		t.Fatal("SetAsMain must reject failed BoxInstance")
	}
	_ = badBox.Close()

	// 3. Closed instance rejects SetAsMain and LookupDomainWithTag.
	const minimalCfg = `{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"direct"}]}`
	inst, err := NewTestSingBoxInstance(minimalCfg, nil)
	if err != nil {
		t.Fatalf("NewTestSingBoxInstance: %v", err)
	}
	if _, err := inst.LookupDomainWithTag("example.com", "", 500); err == nil {
		t.Fatal("expected LookupDomainWithTag on unstarted box to fail")
	}
	if err := inst.Start(); err != nil {
		t.Fatalf("Start: %v", err)
	}
	inst.SetAsMain()

	// ResetAllConnections(true) must work safely (including nil intfBox) concurrently with Close().
	prevIntf := intfBox
	intfBox = nil
	t.Cleanup(func() { intfBox = prevIntf })

	var wg sync.WaitGroup
	wg.Add(3)
	go func() {
		defer wg.Done()
		ResetAllConnections(true)
	}()
	go func() {
		defer wg.Done()
		inst.SetAsMain()
	}()
	go func() {
		defer wg.Done()
		_ = inst.Close()
	}()
	wg.Wait()

	// After Close(), SetAsMain must NOT re-register closed instance.
	inst.SetAsMain()
	if hasActiveMainInstance() {
		t.Fatal("SetAsMain must reject closed BoxInstance")
	}
}

func TestExchangeContextSyncOnceAndIPv6ZoneStripping(t *testing.T) {
	done := make(chan struct{})
	ec := &ExchangeContext{
		context: context.Background(),
		doneCh:  done,
		done:    func() { close(done) },
	}
	ec.Success("1.1.1.1\nfe80::1%wlan0\n[2001:db8::1]\nnot-an-ip\n\n")
	<-done

	if len(ec.addresses) != 3 {
		t.Fatalf("parsed %d addresses (%v), want 3", len(ec.addresses), ec.addresses)
	}
	if ec.addresses[0].String() != "1.1.1.1" ||
		ec.addresses[1].String() != "fe80::1" ||
		ec.addresses[1].Zone() != "" ||
		ec.addresses[2].String() != "2001:db8::1" {
		t.Fatalf("unexpected parsed addresses: %v", ec.addresses)
	}

	// Subsequent callbacks must be ignored via sync.Once without racing!
	var wg sync.WaitGroup
	for i := 0; i < 16; i++ {
		wg.Add(3)
		go func() {
			defer wg.Done()
			ec.Success("8.8.8.8")
		}()
		go func() {
			defer wg.Done()
			ec.ErrorCode(2)
		}()
		go func() {
			defer wg.Done()
			ec.ErrnoCode(int32(syscall.EIO))
		}()
	}
	wg.Wait()
	if ec.error != nil || len(ec.addresses) != 3 {
		t.Fatalf("ExchangeContext mutated after completion: addrs=%v err=%v", ec.addresses, ec.error)
	}
}

func TestExtractZipStageOutDirAndConcurrentUnxz(t *testing.T) {
	// 1. Zip containing an entry literally named "archive.zip" must extract cleanly into stageDir/out!
	parentDir := t.TempDir()
	dstDir := filepath.Join(parentDir, "dash")

	var buf bytes.Buffer
	zw := zip.NewWriter(&buf)
	for _, entry := range []struct {
		name string
		body string
	}{
		{"archive.zip", "nested-archive-bytes"},
		{"index.html", "<html>ok</html>"},
	} {
		fw, err := zw.Create(entry.name)
		if err != nil {
			t.Fatal(err)
		}
		_, _ = io.WriteString(fw, entry.body)
	}
	if err := zw.Close(); err != nil {
		t.Fatal(err)
	}

	if err := extractZipToDirAtomic(bytes.NewReader(buf.Bytes()), parentDir, dstDir, ""); err != nil {
		t.Fatalf("extractZipToDirAtomic failed: %v", err)
	}
	if got, err := os.ReadFile(filepath.Join(dstDir, "archive.zip")); err != nil || string(got) != "nested-archive-bytes" {
		t.Fatalf("extracted archive.zip entry = (%q, %v)", string(got), err)
	}

	// 2. Concurrent Unxz in the same directory must not collide on temp file names.
	xzDir := t.TempDir()
	archivePath := filepath.Join(xzDir, "data.xz")
	var xzBuf bytes.Buffer
	xw, err := xz.NewWriter(&xzBuf)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = xw.Write([]byte("concurrent-unxz-payload"))
	if err := xw.Close(); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(archivePath, xzBuf.Bytes(), 0o644); err != nil {
		t.Fatal(err)
	}

	var wg sync.WaitGroup
	errCh := make(chan error, 8)
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			dst := filepath.Join(xzDir, "out.db")
			errCh <- Unxz(archivePath, dst)
		}(i)
	}
	wg.Wait()
	close(errCh)
	for err := range errCh {
		if err != nil {
			t.Fatalf("concurrent Unxz failed: %v", err)
		}
	}
}
