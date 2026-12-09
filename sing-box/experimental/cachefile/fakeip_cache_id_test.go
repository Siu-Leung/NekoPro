package cachefile

import (
	"context"
	"net/netip"
	"path/filepath"
	"testing"

	"github.com/sagernet/bbolt"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/logger"
)

func openTestCacheFile(t *testing.T, dbPath string, cacheID string, storeFakeIP bool) (*CacheFile, func()) {
	t.Helper()
	cf := New(context.Background(), logger.NOP(), option.CacheFileOptions{
		Enabled:     true,
		Path:        dbPath,
		CacheID:     cacheID,
		StoreFakeIP: storeFakeIP,
	})
	scope := adapter.NewScope(context.Background(), log.NewNOPFactory().Logger())
	if err := cf.Start(adapter.StartStateInitialize, scope); err != nil {
		t.Fatalf("Start(%q, storeFakeIP=%v): %v", cacheID, storeFakeIP, err)
	}
	return cf, func() {
		if err := scope.Close(); err != nil {
			t.Fatalf("Close(%q): %v", cacheID, err)
		}
	}
}

func TestFakeIPCacheIDSubBucketIsolationAndRootBackwardCompat(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "cache.db")

	inet4Range := netip.MustParsePrefix("198.18.0.0/15")
	inet6Range := netip.MustParsePrefix("fc00::/18")

	g1IP4 := netip.MustParseAddr("198.18.0.10")
	g1IP6 := netip.MustParseAddr("fc00::10")
	g2IP4 := netip.MustParseAddr("198.18.0.10") // deliberately same FakeIP address in group-2!
	g2IP6 := netip.MustParseAddr("fc00::20")
	rootIP4 := netip.MustParseAddr("198.18.0.99")
	rootIP6 := netip.MustParseAddr("fc00::99")

	// 1. Populate group-1 FakeIP metadata + IPv4/IPv6 forward & reverse mappings.
	cf1, close1 := openTestCacheFile(t, dbPath, "group-1", true)
	meta1 := &adapter.FakeIPMetadata{
		Inet4Range:   inet4Range,
		Inet6Range:   inet6Range,
		Inet4Current: g1IP4,
		Inet6Current: g1IP6,
	}
	if err := cf1.FakeIPSaveMetadata(meta1); err != nil {
		t.Fatalf("group-1 FakeIPSaveMetadata: %v", err)
	}
	if err := cf1.FakeIPStore(g1IP4, "alpha.group1.example"); err != nil {
		t.Fatalf("group-1 FakeIPStore v4: %v", err)
	}
	if err := cf1.FakeIPStore(g1IP6, "alpha6.group1.example"); err != nil {
		t.Fatalf("group-1 FakeIPStore v6: %v", err)
	}
	close1()

	// 2. Open group-2 on the same cache.db: must see empty FakeIP state, write conflicting IPs, and reset cleanly.
	cf2, close2 := openTestCacheFile(t, dbPath, "group-2", true)
	if got := cf2.FakeIPMetadata(); got != nil {
		t.Fatalf("group-2 unexpectedly saw FakeIPMetadata: %+v", got)
	}
	if dom, ok := cf2.FakeIPLoad(g1IP4); ok {
		t.Fatalf("group-2 unexpectedly loaded group-1 IPv4 %s -> %q", g1IP4, dom)
	}
	if addr, ok := cf2.FakeIPLoadDomain("alpha.group1.example", false); ok {
		t.Fatalf("group-2 unexpectedly loaded group-1 domain -> %s", addr)
	}

	meta2 := &adapter.FakeIPMetadata{
		Inet4Range:   inet4Range,
		Inet6Range:   inet6Range,
		Inet4Current: netip.MustParseAddr("198.18.1.55"),
		Inet6Current: g2IP6,
	}
	if err := cf2.FakeIPSaveMetadata(meta2); err != nil {
		t.Fatalf("group-2 FakeIPSaveMetadata: %v", err)
	}
	if err := cf2.FakeIPStore(g2IP4, "beta.group2.example"); err != nil {
		t.Fatalf("group-2 FakeIPStore v4: %v", err)
	}
	if err := cf2.FakeIPStore(g2IP6, "beta6.group2.example"); err != nil {
		t.Fatalf("group-2 FakeIPStore v6: %v", err)
	}
	if dom, ok := cf2.FakeIPLoad(g2IP4); !ok || dom != "beta.group2.example" {
		t.Fatalf("group-2 FakeIPLoad v4 = (%q, %v), want beta.group2.example", dom, ok)
	}
	if addr, ok := cf2.FakeIPLoadDomain("beta6.group2.example", true); !ok || addr != g2IP6 {
		t.Fatalf("group-2 FakeIPLoadDomain v6 = (%s, %v), want %s", addr, ok, g2IP6)
	}
	close2()

	// 3. Reopen group-1 after group-2 wrote conflicting FakeIP address 198.18.0.10: group-1 state must be intact.
	cf1Reopen, close1Reopen := openTestCacheFile(t, dbPath, "group-1", true)
	gotMeta1 := cf1Reopen.FakeIPMetadata()
	if gotMeta1 == nil || gotMeta1.Inet4Current != g1IP4 || gotMeta1.Inet6Current != g1IP6 {
		t.Fatalf("group-1 metadata corrupted after group-2 write: %+v", gotMeta1)
	}
	if dom, ok := cf1Reopen.FakeIPLoad(g1IP4); !ok || dom != "alpha.group1.example" {
		t.Fatalf("group-1 FakeIPLoad v4 = (%q, %v), want alpha.group1.example", dom, ok)
	}
	if addr, ok := cf1Reopen.FakeIPLoadDomain("alpha.group1.example", false); !ok || addr != g1IP4 {
		t.Fatalf("group-1 FakeIPLoadDomain v4 = (%s, %v), want %s", addr, ok, g1IP4)
	}
	if dom, ok := cf1Reopen.FakeIPLoad(g1IP6); !ok || dom != "alpha6.group1.example" {
		t.Fatalf("group-1 FakeIPLoad v6 = (%q, %v), want alpha6.group1.example", dom, ok)
	}
	if addr, ok := cf1Reopen.FakeIPLoadDomain("alpha6.group1.example", true); !ok || addr != g1IP6 {
		t.Fatalf("group-1 FakeIPLoadDomain v6 = (%s, %v), want %s", addr, ok, g1IP6)
	}
	close1Reopen()

	// 4. Open group-2 and call FakeIPReset(); verify group-2 is wiped while group-1 survives reopening.
	cf2Reset, close2Reset := openTestCacheFile(t, dbPath, "group-2", true)
	if err := cf2Reset.FakeIPReset(); err != nil {
		t.Fatalf("group-2 FakeIPReset: %v", err)
	}
	if got := cf2Reset.FakeIPMetadata(); got != nil {
		t.Fatalf("group-2 metadata still present after reset: %+v", got)
	}
	if _, ok := cf2Reset.FakeIPLoad(g2IP4); ok {
		t.Fatal("group-2 IPv4 mapping still present after reset")
	}
	close2Reset()

	// Also reopen group-2 with StoreFakeIP=false to verify !storeFakeIP startup cleanup does not touch group-1.
	_, close2Disabled := openTestCacheFile(t, dbPath, "group-2", false)
	close2Disabled()

	cf1AfterReset, close1AfterReset := openTestCacheFile(t, dbPath, "group-1", true)
	if dom, ok := cf1AfterReset.FakeIPLoad(g1IP4); !ok || dom != "alpha.group1.example" {
		t.Fatalf("group-1 IPv4 lost after group-2 reset: (%q, %v)", dom, ok)
	}
	if addr, ok := cf1AfterReset.FakeIPLoadDomain("alpha6.group1.example", true); !ok || addr != g1IP6 {
		t.Fatalf("group-1 IPv6 reverse mapping lost after group-2 reset: (%s, %v)", addr, ok)
	}
	close1AfterReset()

	// 5. Empty CacheID ("") must continue reading/writing root buckets backward-compatibly without colliding with group-1.
	cfRoot, closeRoot := openTestCacheFile(t, dbPath, "", true)
	if got := cfRoot.FakeIPMetadata(); got != nil {
		t.Fatalf("root CacheID unexpectedly saw sub-bucket metadata: %+v", got)
	}
	if _, ok := cfRoot.FakeIPLoad(g1IP4); ok {
		t.Fatal("root CacheID unexpectedly saw group-1 IPv4 mapping")
	}
	rootMeta := &adapter.FakeIPMetadata{
		Inet4Range:   inet4Range,
		Inet6Range:   inet6Range,
		Inet4Current: rootIP4,
		Inet6Current: rootIP6,
	}
	if err := cfRoot.FakeIPSaveMetadata(rootMeta); err != nil {
		t.Fatalf("root FakeIPSaveMetadata: %v", err)
	}
	if err := cfRoot.FakeIPStore(rootIP4, "root.example"); err != nil {
		t.Fatalf("root FakeIPStore v4: %v", err)
	}
	if err := cfRoot.FakeIPStore(rootIP6, "root6.example"); err != nil {
		t.Fatalf("root FakeIPStore v6: %v", err)
	}
	closeRoot()

	// Inspect raw bbolt layout directly to verify root buckets exist at top-level and group-1 buckets live under \x00group-1.
	rawDB, err := bbolt.Open(dbPath, 0o666, &bbolt.Options{ReadOnly: true})
	if err != nil {
		t.Fatalf("bbolt.Open raw: %v", err)
	}
	err = rawDB.View(func(tx *bbolt.Tx) error {
		for _, bName := range [][]byte{bucketFakeIP, bucketFakeIPDomain4, bucketFakeIPDomain6} {
			if tx.Bucket(bName) == nil {
				t.Fatalf("expected root bucket %q for empty CacheID", string(bName))
			}
		}
		g1Bucket := tx.Bucket(append([]byte{0}, []byte("group-1")...))
		if g1Bucket == nil {
			t.Fatal("expected \\x00group-1 bucket")
		}
		for _, bName := range [][]byte{bucketFakeIP, bucketFakeIPDomain4, bucketFakeIPDomain6} {
			if g1Bucket.Bucket(bName) == nil {
				t.Fatalf("expected sub-bucket %q inside \\x00group-1", string(bName))
			}
		}
		return nil
	})
	_ = rawDB.Close()
	if err != nil {
		t.Fatal(err)
	}

	// 6. Disabling StoreFakeIP on root ("") cleans root FakeIP buckets while preserving group-1 FakeIP sub-buckets.
	_, closeRootDisabled := openTestCacheFile(t, dbPath, "", false)
	closeRootDisabled()

	cfRootCheck, closeRootCheck := openTestCacheFile(t, dbPath, "", true)
	if got := cfRootCheck.FakeIPMetadata(); got != nil {
		t.Fatalf("expected root FakeIP metadata cleaned after StoreFakeIP=false, got %+v", got)
	}
	if _, ok := cfRootCheck.FakeIPLoad(rootIP4); ok {
		t.Fatal("expected root FakeIP mapping cleaned after StoreFakeIP=false")
	}
	closeRootCheck()

	cf1Final, close1Final := openTestCacheFile(t, dbPath, "group-1", true)
	if dom, ok := cf1Final.FakeIPLoad(g1IP4); !ok || dom != "alpha.group1.example" {
		t.Fatalf("group-1 IPv4 lost after root StoreFakeIP=false cleanup: (%q, %v)", dom, ok)
	}
	close1Final()
}

func TestFakeIPReserveAndSubBucketDisableCleanupIsolation(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "cache.db")
	inet4Range := netip.MustParsePrefix("198.18.0.0/15")

	ip1 := netip.MustParseAddr("198.18.0.2")
	ip2 := netip.MustParseAddr("198.18.0.3")
	ip3 := netip.MustParseAddr("198.18.0.4")

	// Populate both group-1 and group-2 with the exact same FakeIP addresses + selected proxy state.
	cf1, close1 := openTestCacheFile(t, dbPath, "group-1", true)
	if err := cf1.StoreSelected("Proxy", "node-a"); err != nil {
		t.Fatal(err)
	}
	if err := cf1.FakeIPStore(ip2, "two.g1.example"); err != nil {
		t.Fatal(err)
	}
	if err := cf1.FakeIPStore(ip3, "three.g1.example"); err != nil {
		t.Fatal(err)
	}
	close1()

	cf2, close2 := openTestCacheFile(t, dbPath, "group-2", true)
	if err := cf2.FakeIPStore(ip2, "two.g2.example"); err != nil {
		t.Fatal(err)
	}
	if err := cf2.FakeIPStore(ip3, "three.g2.example"); err != nil {
		t.Fatal(err)
	}
	close2()

	// Reserve (ip1, ip2] in group-1 -> evicts ip2 ONLY in group-1, leaving ip3 in group-1 and ip2 in group-2.
	cf1Reserve, close1Reserve := openTestCacheFile(t, dbPath, "group-1", true)
	meta := &adapter.FakeIPMetadata{Inet4Range: inet4Range, Inet4Current: ip1}
	if err := cf1Reserve.FakeIPReserve(meta, ip1, ip2); err != nil {
		t.Fatalf("FakeIPReserve: %v", err)
	}
	if _, ok := cf1Reserve.FakeIPLoad(ip2); ok {
		t.Fatal("expected ip2 evicted in group-1 by FakeIPReserve")
	}
	if dom, ok := cf1Reserve.FakeIPLoad(ip3); !ok || dom != "three.g1.example" {
		t.Fatalf("expected ip3 retained in group-1, got (%q, %v)", dom, ok)
	}
	close1Reserve()

	cf2Verify, close2Verify := openTestCacheFile(t, dbPath, "group-2", true)
	if dom, ok := cf2Verify.FakeIPLoad(ip2); !ok || dom != "two.g2.example" {
		t.Fatalf("group-2 ip2 evicted by group-1 FakeIPReserve: (%q, %v)", dom, ok)
	}
	close2Verify()

	// Disabling StoreFakeIP on group-1 cleans group-1 FakeIP sub-buckets while preserving group-1 selected and group-2 FakeIP.
	cf1Disable, close1Disable := openTestCacheFile(t, dbPath, "group-1", false)
	if sel := cf1Disable.LoadSelected("Proxy"); sel != "node-a" {
		t.Fatalf("group-1 selected lost: %q", sel)
	}
	close1Disable()

	cf1Reopen, close1Reopen := openTestCacheFile(t, dbPath, "group-1", true)
	if _, ok := cf1Reopen.FakeIPLoad(ip3); ok {
		t.Fatal("expected group-1 FakeIP sub-bucket cleaned when reopened earlier with StoreFakeIP=false")
	}
	if sel := cf1Reopen.LoadSelected("Proxy"); sel != "node-a" {
		t.Fatalf("group-1 selected lost on reopen: %q", sel)
	}
	close1Reopen()

	cf2Final, close2Final := openTestCacheFile(t, dbPath, "group-2", true)
	if dom, ok := cf2Final.FakeIPLoad(ip2); !ok || dom != "two.g2.example" {
		t.Fatalf("group-2 FakeIP lost after group-1 StoreFakeIP=false: (%q, %v)", dom, ok)
	}
	close2Final()
}

