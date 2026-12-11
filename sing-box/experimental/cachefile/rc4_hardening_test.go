package cachefile

import (
	"context"
	"encoding/binary"
	"errors"
	"net/netip"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/bbolt"
	bboltErrors "github.com/sagernet/bbolt/errors"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/logger"
)

func TestCacheFileConcurrentCloseAndResetSafety(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "cache.db")
	cf := New(context.Background(), logger.NOP(), option.CacheFileOptions{
		Enabled:     true,
		Path:        dbPath,
		StoreFakeIP: true,
		StoreDNS:    true,
		StoreRDRC:   true,
	})
	scope := adapter.NewScope(context.Background(), log.NewNOPFactory().Logger())
	if err := cf.Start(adapter.StartStateInitialize, scope); err != nil {
		t.Fatal(err)
	}
	if err := cf.Start(adapter.StartStateStart, scope); err != nil {
		t.Fatal(err)
	}

	var wg sync.WaitGroup
	for i := 0; i < 16; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			ip := netip.AddrFrom4([4]byte{198, 18, 0, byte(i + 2)})
			for j := 0; j < 20; j++ {
				_ = cf.StoreSelected("Proxy", "node")
				_ = cf.LoadSelected("Proxy")
				_ = cf.FakeIPStore(ip, "example.com")
				_, _ = cf.FakeIPLoad(ip)
				_ = cf.SaveDNSCache("remote", "example.com.", 1, []byte("dns"), time.Now().Add(time.Minute))
			}
		}(i)
	}
	wg.Add(1)
	go func() {
		defer wg.Done()
		time.Sleep(5 * time.Millisecond)
		_ = scope.Close()
	}()
	wg.Wait()

	// Subsequent operations after Close must fail with ErrDatabaseNotOpen and never reopen DB.
	err := cf.StoreSelected("Proxy", "after-close")
	if !errors.Is(err, bboltErrors.ErrDatabaseNotOpen) {
		t.Fatalf("StoreSelected after Close = %v, want ErrDatabaseNotOpen", err)
	}
	// resetDB after Close must be a no-op and leave DB nil.
	cf.resetDB(nil, "simulated post-close panic")
	if cf.database() != nil {
		t.Fatal("expected database() == nil after Close + resetDB")
	}
}

func TestCacheFileLoadRDRCCorruptShortEntryDeletedWithoutResettingDB(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "cache.db")
	cf := New(context.Background(), logger.NOP(), option.CacheFileOptions{
		Enabled:   true,
		Path:      dbPath,
		StoreRDRC: true,
	})
	scope := adapter.NewScope(context.Background(), log.NewNOPFactory().Logger())
	defer scope.Close()
	if err := cf.Start(adapter.StartStateInitialize, scope); err != nil {
		t.Fatal(err)
	}

	// Write a sentinel value in another bucket to prove the DB is NOT wiped.
	if err := cf.StoreSelected("Proxy", "keep-me"); err != nil {
		t.Fatal(err)
	}

	// Inject a corrupt 3-byte RDRC value directly into bbolt.
	qName := "corrupt.example."
	var qType uint16 = 1
	key := make([]byte, 2+len(qName))
	binary.BigEndian.PutUint16(key, qType)
	copy(key[2:], qName)
	err := cf.update(func(tx *bbolt.Tx) error {
		b, err := cCreateRDRCBucket(cf, tx, "dns-remote")
		if err != nil {
			return err
		}
		return b.Put(key, []byte{1, 2, 3})
	})
	if err != nil {
		t.Fatal(err)
	}

	// LoadRDRC must treat short entry as cache miss, delete the corrupt key, and preserve the DB.
	if rejected := cf.LoadRDRC("dns-remote", qName, qType); rejected {
		t.Fatal("expected corrupt short RDRC entry to return rejected=false")
	}
	if sel := cf.LoadSelected("Proxy"); sel != "keep-me" {
		t.Fatalf("DB was unexpectedly reset: LoadSelected = %q, want keep-me", sel)
	}

	// Confirm the corrupt key was deleted.
	var stillPresent bool
	_ = cf.view(func(tx *bbolt.Tx) error {
		b := cf.bucket(tx, bucketRDRC)
		if b != nil {
			tb := b.Bucket([]byte("dns-remote"))
			if tb != nil && tb.Get(key) != nil {
				stillPresent = true
			}
		}
		return nil
	})
	if stillPresent {
		t.Fatal("expected corrupt short RDRC key to be deleted")
	}
}

func cCreateRDRCBucket(cf *CacheFile, tx *bbolt.Tx, transport string) (*bbolt.Bucket, error) {
	b, err := cf.createBucket(tx, bucketRDRC)
	if err != nil {
		return nil, err
	}
	return b.CreateBucketIfNotExists([]byte(transport))
}

func TestCacheFileAsyncWritersRespectClearGeneration(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "cache.db")
	cf := New(context.Background(), logger.NOP(), option.CacheFileOptions{
		Enabled:     true,
		Path:        dbPath,
		StoreDNS:    true,
		StoreRDRC:   true,
		StoreFakeIP: true,
	})
	scope := adapter.NewScope(context.Background(), log.NewNOPFactory().Logger())
	defer scope.Close()
	if err := cf.Start(adapter.StartStateInitialize, scope); err != nil {
		t.Fatal(err)
	}

	t.Run("DNSCache stale generation write ignored after ClearDNSCache", func(t *testing.T) {
		staleGen := cf.dnsCacheGen.Load()
		if err := cf.ClearDNSCache(); err != nil {
			t.Fatal(err)
		}
		if err := cf.saveDNSCacheWithGeneration("remote", "stale.example.", 1, []byte("old"), time.Now().Add(time.Hour), &staleGen); err != nil {
			t.Fatal(err)
		}
		if _, _, loaded := cf.LoadDNSCache("remote", "stale.example.", 1); loaded {
			t.Fatal("stale DNS cache write repopulated after ClearDNSCache")
		}
	})

	t.Run("RDRC stale generation write ignored after clearRDRC", func(t *testing.T) {
		staleGen := cf.rdrcGen.Load()
		cf.clearRDRC()
		if err := cf.saveRDRCWithGeneration("remote", "stale.example.", 1, &staleGen); err != nil {
			t.Fatal(err)
		}
		if cf.LoadRDRC("remote", "stale.example.", 1) {
			t.Fatal("stale RDRC write repopulated after clearRDRC")
		}
	})

	t.Run("FakeIP stale generation write ignored after FakeIPReset", func(t *testing.T) {
		staleGen := cf.fakeIPGen.Load()
		if err := cf.FakeIPReset(); err != nil {
			t.Fatal(err)
		}
		ip := netip.MustParseAddr("198.18.0.42")
		if err := cf.fakeIPStoreWithGeneration(ip, "stale.example", &staleGen); err != nil {
			t.Fatal(err)
		}
		if _, ok := cf.FakeIPLoad(ip); ok {
			t.Fatal("stale FakeIP write repopulated after FakeIPReset")
		}
	})
}

func TestCacheFileCleanupLoopExitsOnScopeClose(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "cache.db")
	cf := New(context.Background(), logger.NOP(), option.CacheFileOptions{
		Enabled:  true,
		Path:     dbPath,
		StoreDNS: true,
	})
	scope := adapter.NewScope(context.Background(), log.NewNOPFactory().Logger())
	if err := cf.Start(adapter.StartStateInitialize, scope); err != nil {
		t.Fatal(err)
	}

	exited := make(chan struct{})
	go func() {
		defer close(exited)
		cf.loopCacheCleanup(scope.Context(), 50*time.Millisecond, func() {})
	}()

	if err := scope.Close(); err != nil {
		t.Fatal(err)
	}
	select {
	case <-exited:
	case <-time.After(2 * time.Second):
		t.Fatal("loopCacheCleanup did not exit after scope.Close()")
	}
}

func TestCacheFileFakeIPOverwriteAndReserveCloneSlices(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "cache.db")
	cf, closeFn := openTestCacheFile(t, dbPath, "", true)
	defer closeFn()

	ip := netip.MustParseAddr("198.18.0.10")
	if err := cf.FakeIPStore(ip, "old.example"); err != nil {
		t.Fatal(err)
	}
	if err := cf.FakeIPStore(ip, "new.example"); err != nil {
		t.Fatal(err)
	}
	if _, ok := cf.FakeIPLoadDomain("old.example", false); ok {
		t.Fatal("expected old.example reverse mapping removed after IP overwrite")
	}
	if got, ok := cf.FakeIPLoadDomain("new.example", false); !ok || got != ip {
		t.Fatalf("FakeIPLoadDomain(new.example) = (%s, %v), want %s", got, ok, ip)
	}

	// Populate a large batch to force bbolt page splits during deleteFakeIPRange.
	for i := 20; i < 120; i++ {
		addr := netip.AddrFrom4([4]byte{198, 18, 0, byte(i)})
		if err := cf.FakeIPStore(addr, "host-"+addr.String()+".example"); err != nil {
			t.Fatal(err)
		}
	}
	meta := &adapter.FakeIPMetadata{
		Inet4Range:   netip.MustParsePrefix("198.18.0.0/16"),
		Inet4Current: netip.MustParseAddr("198.18.0.120"),
	}
	if err := cf.FakeIPReserve(meta, netip.MustParseAddr("198.18.0.19"), netip.MustParseAddr("198.18.0.119")); err != nil {
		t.Fatal(err)
	}
	for i := 20; i < 120; i++ {
		addr := netip.AddrFrom4([4]byte{198, 18, 0, byte(i)})
		if dom, ok := cf.FakeIPLoad(addr); ok {
			t.Fatalf("expected %s evicted by FakeIPReserve, still mapped to %q", addr, dom)
		}
		if got, ok := cf.FakeIPLoadDomain("host-"+addr.String()+".example", false); ok {
			t.Fatalf("expected reverse mapping for %s evicted, still mapped to %s", addr, got)
		}
	}
}

func TestCacheFileConcurrentCloseWaitsAndPropagatesError(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "cache.db")
	cf := New(context.Background(), logger.NOP(), option.CacheFileOptions{
		Enabled: true,
		Path:    dbPath,
	})
	if err := cf.Start(adapter.StartStateInitialize, nil); err != nil {
		t.Fatal(err)
	}

	sentinel := errors.New("bbolt close failure")
	entered := make(chan struct{})
	release := make(chan struct{})
	var closeCalls atomic.Int32
	cf.closeDB = func(db *bbolt.DB) error {
		closeCalls.Add(1)
		close(entered)
		<-release
		_ = db.Close()
		return sentinel
	}

	const callers = 4
	errCh := make(chan error, callers)
	var wg sync.WaitGroup
	for range callers {
		wg.Add(1)
		go func() {
			defer wg.Done()
			errCh <- cf.Close()
		}()
	}

	select {
	case <-entered:
	case <-time.After(2 * time.Second):
		t.Fatal("db.Close did not start")
	}

	// No concurrent Close() caller may return before db.Close finishes.
	select {
	case err := <-errCh:
		t.Fatalf("concurrent CacheFile.Close() returned early with %v", err)
	case <-time.After(50 * time.Millisecond):
	}

	close(release)
	wg.Wait()
	close(errCh)

	if got := closeCalls.Load(); got != 1 {
		t.Fatalf("db.Close called %d times, want 1", got)
	}
	for err := range errCh {
		if !errors.Is(err, sentinel) {
			t.Fatalf("Close() err = %v, want %v", err, sentinel)
		}
	}
}

func TestCacheFileConcurrentCloseReleasesFileLockBeforeReturn(t *testing.T) {
	dbPath := filepath.Join(t.TempDir(), "cache.db")
	cf := New(context.Background(), logger.NOP(), option.CacheFileOptions{
		Enabled: true,
		Path:    dbPath,
	})
	if err := cf.Start(adapter.StartStateInitialize, nil); err != nil {
		t.Fatal(err)
	}

	entered := make(chan struct{})
	release := make(chan struct{})
	cf.closeDB = func(db *bbolt.DB) error {
		close(entered)
		<-release
		return db.Close()
	}

	firstDone := make(chan error, 1)
	go func() {
		firstDone <- cf.Close()
	}()
	<-entered

	secondDone := make(chan error, 1)
	go func() {
		err := cf.Close()
		if err != nil {
			secondDone <- err
			return
		}
		// Immediately reopening bbolt with a short timeout proves the file lock is already released.
		reopened, openErr := bbolt.Open(dbPath, 0o666, &bbolt.Options{Timeout: 100 * time.Millisecond})
		if openErr != nil {
			secondDone <- openErr
			return
		}
		secondDone <- reopened.Close()
	}()

	select {
	case err := <-secondDone:
		t.Fatalf("second Close() returned before first Close() released bbolt lock: %v", err)
	case <-time.After(50 * time.Millisecond):
	}

	close(release)
	if err := <-firstDone; err != nil {
		t.Fatalf("first Close(): %v", err)
	}
	if err := <-secondDone; err != nil {
		t.Fatalf("second Close() + immediate bbolt reopen failed: %v", err)
	}
}
