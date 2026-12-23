package libcore

import (
	"bytes"
	"context"
	"errors"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/Mahdi-zarei/speedtest-go/speedtest"
	mDNS "github.com/miekg/dns"
	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/option"
	"github.com/ulikunitz/xz"
)

func TestResolveStrictProxyDialerUnwrapsSelectorAndRejectsDirectLeaf(t *testing.T) {
	selectorToDirectCfg := `{
		"log":{"disabled":true},
		"outbounds":[
			{"type":"selector","tag":"proxy","outbounds":["direct","node-a"],"default":"direct"},
			{"type":"socks","tag":"node-a","server":"127.0.0.1","server_port":1080},
			{"type":"direct","tag":"direct"}
		]
	}`
	inst, err := NewTestSingBoxInstance(selectorToDirectCfg, nil)
	if err != nil {
		t.Fatalf("NewTestSingBoxInstance: %v", err)
	}
	defer inst.Close()
	if err := inst.Start(); err != nil {
		t.Fatalf("Start: %v", err)
	}

	if _, err := resolveStrictProxyDialer(inst.Box); err == nil {
		t.Fatal("expected selector pointing to direct leaf to be rejected")
	}

	if !inst.SelectOutbound("node-a") {
		t.Fatal("SelectOutbound(node-a) returned false")
	}
	leaf, err := resolveStrictProxyDialer(inst.Box)
	if err != nil {
		t.Fatalf("expected selector pointing to socks leaf to succeed, got %v", err)
	}
	if leaf.Tag() != "node-a" {
		t.Fatalf("resolved leaf tag = %q, want node-a", leaf.Tag())
	}
}

func TestSetV2rayStatsIgnoredAfterStartAndResetAllConnectionsGuardsState(t *testing.T) {
	cfg := `{
		"log":{"disabled":true},
		"outbounds":[{"type":"direct","tag":"direct"}]
	}`
	inst, err := NewTestSingBoxInstance(cfg, nil)
	if err != nil {
		t.Fatalf("NewTestSingBoxInstance: %v", err)
	}
	defer inst.Close()

	// Unstarted mainInstance with nil/idle state must not panic on ResetAllConnections.
	mainInstanceAccess.Lock()
	prevMain := mainInstance
	mainInstance = &BoxInstance{state: boxStateIdle}
	mainInstanceAccess.Unlock()
	t.Cleanup(func() {
		mainInstanceAccess.Lock()
		mainInstance = prevMain
		mainInstanceAccess.Unlock()
	})
	ResetAllConnections(true)

	if err := inst.Start(); err != nil {
		t.Fatalf("Start: %v", err)
	}
	// Calling SetV2rayStats after Start() must be ignored safely without mutating Router.trackers.
	inst.SetV2rayStats("direct")
	if inst.statsService.Load() != nil {
		t.Fatal("expected SetV2rayStats after Start() to leave statsService nil")
	}
	if got := inst.QueryStats("direct", "uplink"); got != 0 {
		t.Fatalf("QueryStats = %d, want 0", got)
	}
}

func TestPinnedProtectServerSurvivesBoxClose(t *testing.T) {
	origDir, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	tmpDir := t.TempDir()
	if err := os.Chdir(tmpDir); err != nil {
		t.Fatal(err)
	}
	owner := StartProtectServer()
	t.Cleanup(func() {
		StopProtectServer(owner)
		_ = os.Chdir(origDir)
	})

	if _, err := os.Stat(filepath.Join(tmpDir, protectSocketPath)); err != nil {
		t.Fatalf("expected protect_path socket to exist after StartProtectServer: %v", err)
	}

	b := &BoxInstance{}
	b.SetAsMain()
	_ = b.Close()

	protectMu.Lock()
	stillRunning := protectCloser != nil && protectServerOwner == owner
	protectMu.Unlock()
	if !stillRunning {
		t.Fatal("expected pinned protect server to stay alive across BoxInstance.Close()")
	}

	StopProtectServer(owner)
	protectMu.Lock()
	stopped := protectCloser == nil && protectServerOwner == 0
	protectMu.Unlock()
	if !stopped {
		t.Fatal("expected StopProtectServer to unpin and close protect server")
	}
}

type countedProtectClose struct {
	calls int
}

func (c *countedProtectClose) Close() error {
	c.calls++
	return nil
}

func TestProtectServerOwnershipAcrossServiceReplacement(t *testing.T) {
	listener := new(countedProtectClose)
	protectMu.Lock()
	if protectCloser != nil || protectServerOwner != 0 {
		protectMu.Unlock()
		t.Fatal("unexpected active protect server")
	}
	protectCloser = listener
	protectMu.Unlock()

	oldOwner := StartProtectServer()
	newOwner := StartProtectServer()
	t.Cleanup(func() { StopProtectServer(newOwner) })
	if oldOwner == 0 || newOwner == 0 || oldOwner == newOwner {
		t.Fatal("expected distinct service ownership tokens")
	}
	StopProtectServer(oldOwner)
	if listener.calls != 0 {
		t.Fatal("old service closed its replacement’s listener")
	}
	active := &BoxInstance{}
	active.SetAsMain()
	t.Cleanup(func() { _ = active.Close() })
	StopProtectServer(newOwner)
	if listener.calls != 0 {
		t.Fatal("stopping the VPN pin closed the active box listener")
	}
	_ = active.Close()
	if listener.calls != 1 {
		t.Fatalf("listener closed %d times after all owners stopped", listener.calls)
	}
}

func TestSendFdToProtectAndAutoDetectInterfaceControlFailClosed(t *testing.T) {
	prevBg := isBgProcess
	isBgProcess = false
	t.Cleanup(func() { isBgProcess = prevBg })

	origDir, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	tmpDir := t.TempDir()
	if err := os.Chdir(tmpDir); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = os.Chdir(origDir) })

	wrapper := &boxPlatformInterfaceWrapper{}
	sockPair, err := syscall.Socketpair(syscall.AF_UNIX, syscall.SOCK_STREAM, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer syscall.Close(sockPair[0])
	defer syscall.Close(sockPair[1])

	// Missing protect_path (ENOENT) must be ignored when VPN is off.
	if err := wrapper.AutoDetectInterfaceControl(sockPair[0]); err != nil {
		t.Fatalf("ENOENT should be ignored when VPN is inactive, got %v", err)
	}

	// Live protect_path returning 0 (rejected) must fail closed!
	ln, err := net.Listen("unix", protectSocketPath)
	if err != nil {
		t.Fatalf("Listen unix: %v", err)
	}
	defer ln.Close()
	go func() {
		conn, acceptErr := ln.Accept()
		if acceptErr != nil {
			return
		}
		defer conn.Close()
		buf := make([]byte, 16)
		_, _ = conn.Read(buf)
		_, _ = conn.Write([]byte{0})
	}()

	if err := wrapper.AutoDetectInterfaceControl(sockPair[0]); err == nil || !strings.Contains(err.Error(), "rejected") {
		t.Fatalf("expected protect rejection to propagate, got %v", err)
	}
}

func TestSpeedTestCandidateValidationAllowsOoklaHttpAndRejectsSSRF(t *testing.T) {
	// Ookla's https://www.speedtest.net/api/js/servers returns http://<host>:8080/speedtest/upload.php entries.
	if err := validateSpeedTestCandidateURL("http://speedtest.isp.example:8080/speedtest/upload.php", DefaultSpeedTestServerListURL); err != nil {
		t.Fatalf("expected standard Ookla http:8080 candidate to succeed, got %v", err)
	}
	if err := validateSpeedTestCandidateURL("https://speedtest.isp.example:8080/speedtest/upload.php", DefaultSpeedTestServerListURL); err != nil {
		t.Fatalf("expected valid public https candidate to succeed, got %v", err)
	}
	if err := validateSpeedTestCandidateURL("http://127.0.0.1:9090/speedtest/upload.php", DefaultSpeedTestServerListURL); !errors.Is(err, errUnsafeRedirect) {
		t.Fatalf("expected loopback SSRF candidate rejection, got %v", err)
	}
	if err := validateSpeedTestCandidateURL("https://192.168.1.1/speedtest/upload.php", DefaultSpeedTestServerListURL); !errors.Is(err, errUnsafeRedirect) {
		t.Fatalf("expected RFC1918 SSRF candidate rejection, got %v", err)
	}
	if err := validateSpeedTestCandidateURL("http://198.18.0.1:8080/speedtest/upload.php", DefaultSpeedTestServerListURL); !errors.Is(err, errUnsafeRedirect) {
		t.Fatalf("expected FakeIP SSRF candidate rejection, got %v", err)
	}
	if err := validateSpeedTestCandidateURL("ftp://speedtest.isp.example/upload.php", DefaultSpeedTestServerListURL); !errors.Is(err, errUnsafeRedirect) {
		t.Fatalf("expected non-HTTP scheme rejection, got %v", err)
	}

	_, _, err := selectLowestLatencyServer(
		context.Background(),
		nil,
		speedtest.Servers{{ID: "1", URL: "https://127.0.0.1:9090/speedtest/upload.php"}},
		DefaultSpeedTestServerListURL,
	)
	if !errors.Is(err, errUnsafeRedirect) {
		t.Fatalf("selectLowestLatencyServer err = %v, want errUnsafeRedirect", err)
	}
}

func TestUnxzAtomicPreservesExistingTargetOnCorruptArchive(t *testing.T) {
	dir := t.TempDir()
	dst := filepath.Join(dir, "geoip.db")
	if err := os.WriteFile(dst, []byte("existing-valid-db"), 0o644); err != nil {
		t.Fatal(err)
	}

	// Corrupt archive must leave existing dst intact and clean up temp file.
	corruptArchive := filepath.Join(dir, "corrupt.xz")
	var validHeader bytes.Buffer
	zw, err := xz.NewWriter(&validHeader)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = zw.Write([]byte("partial-payload"))
	_ = zw.Close()
	// Truncate archive mid-stream so xz.NewReader succeeds on header but io.Copy fails!
	truncated := validHeader.Bytes()[:len(validHeader.Bytes())-6]
	if err := os.WriteFile(corruptArchive, truncated, 0o644); err != nil {
		t.Fatal(err)
	}

	if err := Unxz(corruptArchive, dst); err == nil {
		t.Fatal("expected error for truncated xz archive")
	}
	got, err := os.ReadFile(dst)
	if err != nil || string(got) != "existing-valid-db" {
		t.Fatalf("existing file clobbered on failed Unxz: got %q, err %v", string(got), err)
	}
}

type fixedHandleRawLocal int64

func (fixedHandleRawLocal) Raw() bool                                     { return true }
func (h fixedHandleRawLocal) NetworkHandle() int64                        { return int64(h) }
func (fixedHandleRawLocal) Lookup(*ExchangeContext, string, string) error { return nil }
func (fixedHandleRawLocal) Exchange(*ExchangeContext, []byte) error       { return nil }

func TestPlatformLocalDNSTransportBlocksZeroNetworkHandleWhenMainActive(t *testing.T) {
	prevBg := isBgProcess
	prevRawQuery := rawQueryFunc
	mainInstanceAccess.Lock()
	prevMain := mainInstance
	mainInstance = &BoxInstance{state: boxStateStarted, hasTunInbound: true}
	mainInstanceAccess.Unlock()

	called := false
	var lastHandle int64
	isBgProcess = true
	rawQueryFunc = func(ctx context.Context, networkHandle int64, request []byte) ([]byte, error) {
		called = true
		lastHandle = networkHandle
		resp := new(mDNS.Msg)
		resp.SetReply(new(mDNS.Msg).SetQuestion("example.com.", mDNS.TypeA))
		return resp.Pack()
	}
	t.Cleanup(func() {
		isBgProcess = prevBg
		rawQueryFunc = prevRawQuery
		mainInstanceAccess.Lock()
		mainInstance = prevMain
		mainInstanceAccess.Unlock()
	})

	// 1. :bg with active VPN TUN mainInstance + handle=0 -> ENETUNREACH.
	trZero := newPlatformTransport(fixedHandleRawLocal(0), "dns-local", option.LocalDNSServerOptions{})
	query := new(mDNS.Msg).SetQuestion("example.com.", mDNS.TypeA)
	_, err := trZero.Exchange(context.Background(), query)
	if !errors.Is(err, syscall.ENETUNREACH) {
		t.Fatalf("Exchange(:bg VPN, handle=0) err = %v, want ENETUNREACH", err)
	}
	if called {
		t.Fatal("rawQueryFunc must not be called with networkHandle=0 when VPN mainInstance is active")
	}

	// 2. UI process (!isBgProcess) with sentinel missingPhysicalNetworkHandle (-1) -> ENETUNREACH.
	isBgProcess = false
	trMissing := newPlatformTransport(fixedHandleRawLocal(missingPhysicalNetworkHandle), "dns-local", option.LocalDNSServerOptions{})
	if _, err := trMissing.Exchange(context.Background(), query); !errors.Is(err, syscall.ENETUNREACH) {
		t.Fatalf("Exchange(UI VPN sentinel -1) err = %v, want ENETUNREACH", err)
	}
	if called {
		t.Fatal("rawQueryFunc must not be called on missingPhysicalNetworkHandle sentinel")
	}

	// 3. :bg in Proxy-only mode (hasTunInbound == false) + handle=0 -> allowed (e.g. chained 3rd-party VPN / LAN).
	isBgProcess = true
	mainInstanceAccess.Lock()
	mainInstance = &BoxInstance{state: boxStateStarted, hasTunInbound: false}
	mainInstanceAccess.Unlock()
	if _, err := trZero.Exchange(context.Background(), query); err != nil {
		t.Fatalf("Exchange(:bg Proxy-only, handle=0) unexpected err = %v", err)
	}
	if !called || lastHandle != 0 {
		t.Fatalf("expected rawQueryFunc called with handle=0 in Proxy-only mode, called=%v handle=%d", called, lastHandle)
	}
}

func TestBoxInstanceStartDoesNotNetworkPauseWithInterfaceMonitorStub(t *testing.T) {
	b, err := NewSingBoxInstance(`{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"direct"}]}`, nil)
	if err != nil {
		t.Fatalf("NewSingBoxInstance: %v", err)
	}
	defer b.Close()
	if err := b.Start(); err != nil {
		t.Fatalf("Start: %v", err)
	}
	if b.pauseManager != nil && b.pauseManager.IsNetworkPaused() {
		t.Fatal("pauseManager must not stay NetworkPaused when platform uses interfaceMonitorStub")
	}
}

func TestBoxInstanceSelectedOutboundTagConcurrentRace(t *testing.T) {
	var nilInst *BoxInstance
	if got := nilInst.SelectedOutboundTag(); got != "" {
		t.Fatalf("nil BoxInstance SelectedOutboundTag = %q, want empty", got)
	}

	cfg := `{
		"log":{"disabled":true},
		"outbounds":[
			{"type":"selector","tag":"proxy","outbounds":["node-a","node-b","node-c"],"default":"node-a"},
			{"type":"socks","tag":"node-a","server":"127.0.0.1","server_port":1081},
			{"type":"socks","tag":"node-b","server":"127.0.0.1","server_port":1082},
			{"type":"socks","tag":"node-c","server":"127.0.0.1","server_port":1083},
			{"type":"direct","tag":"direct"}
		]
	}`
	inst, err := NewTestSingBoxInstance(cfg, nil)
	if err != nil {
		t.Fatalf("NewTestSingBoxInstance: %v", err)
	}
	defer inst.Close()

	// Before Start(), selector has not populated selected outbound yet -> returns "".
	if got := inst.SelectedOutboundTag(); got != "" {
		t.Fatalf("pre-Start SelectedOutboundTag = %q, want empty", got)
	}
	if err := inst.Start(); err != nil {
		t.Fatalf("Start: %v", err)
	}
	if got := inst.SelectedOutboundTag(); got != "node-a" {
		t.Fatalf("initial SelectedOutboundTag = %q, want node-a", got)
	}

	tags := []string{"node-a", "node-b", "node-c"}
	done := make(chan struct{})
	go func() {
		defer close(done)
		for i := 0; i < 120; i++ {
			inst.SelectOutbound(tags[i%len(tags)])
		}
		inst.SelectOutbound("node-c")
	}()
	for {
		select {
		case <-done:
			if got := inst.SelectedOutboundTag(); got != "node-c" {
				t.Fatalf("final SelectedOutboundTag = %q, want node-c", got)
			}
			return
		default:
			got := inst.SelectedOutboundTag()
			if got != "node-a" && got != "node-b" && got != "node-c" {
				t.Fatalf("unexpected SelectedOutboundTag during concurrent switching: %q", got)
			}
		}
	}
}

func TestBoxInstanceCloseBlocksConcurrentCallersAndPropagatesError(t *testing.T) {
	t.Run("concurrent Close blocks until inFlight drains and rawBox.Close finishes and propagates error", func(t *testing.T) {
		wantErr := errors.New("simulated rawBox close failure")
		ctx, cancel := context.WithCancel(context.Background())
		closeEntered := make(chan struct{})
		releaseClose := make(chan struct{})
		var closeCalls atomic.Int32

		inst := &BoxInstance{
			ctx:    ctx,
			cancel: cancel,
			state:  boxStateStarted,
			closeRawBox: func(*box.Box) error {
				closeCalls.Add(1)
				close(closeEntered)
				<-releaseClose
				return wantErr
			},
		}

		// Simulate an active in-flight caller holding inFlight before Close starts.
		inst.inFlight.Add(1)

		const callers = 4
		errCh := make(chan error, callers)
		for i := 0; i < callers; i++ {
			go func() {
				errCh <- inst.Close()
			}()
		}

		// Wait for Close to cancel instance context.
		select {
		case <-ctx.Done():
		case <-time.After(2 * time.Second):
			t.Fatal("timed out waiting for BoxInstance.Close to cancel context")
		}

		// While inFlight is held, rawBox.Close must NOT have started and NO Close caller may return!
		select {
		case <-closeEntered:
			t.Fatal("rawBox.Close ran before inFlight drained")
		case err := <-errCh:
			t.Fatalf("Close returned early while inFlight was still active: %v", err)
		case <-time.After(30 * time.Millisecond):
		}

		// Release inFlight -> rawBox.Close must now start.
		inst.inFlight.Done()
		select {
		case <-closeEntered:
		case <-time.After(2 * time.Second):
			t.Fatal("timed out waiting for rawBox.Close to enter")
		}

		// While rawBox.Close is still running, NO concurrent Close caller may return early!
		select {
		case err := <-errCh:
			t.Fatalf("concurrent Close returned early while rawBox.Close was still running: %v", err)
		case <-time.After(40 * time.Millisecond):
		}

		// Unblock rawBox.Close -> ALL concurrent callers must receive wantErr!
		close(releaseClose)
		for i := 0; i < callers; i++ {
			select {
			case err := <-errCh:
				if !errors.Is(err, wantErr) {
					t.Fatalf("caller %d Close err = %v, want %v", i, err, wantErr)
				}
			case <-time.After(2 * time.Second):
				t.Fatalf("timed out waiting for concurrent Close caller %d", i)
			}
		}

		if got := closeCalls.Load(); got != 1 {
			t.Fatalf("rawBox.Close call count = %d, want 1", got)
		}
		if err := inst.Close(); !errors.Is(err, wantErr) {
			t.Fatalf("subsequent Close err = %v, want %v", err, wantErr)
		}
		if got := closeCalls.Load(); got != 1 {
			t.Fatalf("subsequent Close re-invoked rawBox.Close (count=%d)", got)
		}
	})

	t.Run("panic in rawBox.Close is recovered and returned to all callers", func(t *testing.T) {
		closeEntered := make(chan struct{})
		releaseClose := make(chan struct{})
		inst := &BoxInstance{
			state: boxStateStarted,
			closeRawBox: func(*box.Box) error {
				close(closeEntered)
				<-releaseClose
				panic("simulated rawBox.Close panic")
			},
		}

		errCh := make(chan error, 2)
		go func() { errCh <- inst.Close() }()
		<-closeEntered
		go func() { errCh <- inst.Close() }()

		select {
		case err := <-errCh:
			t.Fatalf("second Close returned early before first finished: %v", err)
		case <-time.After(30 * time.Millisecond):
		}

		close(releaseClose)
		for i := 0; i < 2; i++ {
			err := <-errCh
			if err == nil || !strings.Contains(err.Error(), "simulated rawBox.Close panic") {
				t.Fatalf("caller %d err = %v, want recovered panic error", i, err)
			}
		}
	})
}
