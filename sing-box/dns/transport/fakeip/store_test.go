package fakeip

import (
	"context"
	"errors"
	"net/netip"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing/common/logger"
	"github.com/sagernet/sing/service"
)

func TestStoreConcurrentCreateAllocatesUniqueReversibleAddresses(t *testing.T) {
	store, err := NewStore(context.Background(), nil, netip.MustParsePrefix("198.18.0.0/16"), netip.MustParsePrefix("2001:db8:1::/112"))
	if err != nil {
		t.Fatal(err)
	}
	if err := store.Start(); err != nil {
		t.Fatal(err)
	}
	const count = 1000
	addresses := make(chan netip.Addr, count)
	var wg sync.WaitGroup
	for i := 0; i < count; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			address, err := store.Create("domain-"+netip.AddrFrom4([4]byte{10, byte(i >> 8), byte(i), 1}).String(), false)
			if err != nil {
				t.Errorf("create: %v", err)
				return
			}
			addresses <- address
		}(i)
	}
	wg.Wait()
	close(addresses)
	seen := make(map[netip.Addr]bool, count)
	for address := range addresses {
		if seen[address] {
			t.Fatalf("duplicate fake IP %s", address)
		}
		seen[address] = true
		domain, ok := store.Lookup(address)
		if !ok || domain == "" {
			t.Fatalf("address %s is not reversible", address)
		}
	}
	if len(seen) != count {
		t.Fatalf("got %d addresses, want %d", len(seen), count)
	}
}

func TestStoreResetAndCloseAreSynchronizedWithCreate(t *testing.T) {
	store, err := NewStore(context.Background(), nil, netip.MustParsePrefix("198.18.0.0/24"), netip.Prefix{})
	if err != nil {
		t.Fatal(err)
	}
	if err := store.Start(); err != nil {
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	for i := 0; i < 100; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			_, _ = store.Create("d"+netip.AddrFrom4([4]byte{10, 0, 0, byte(i)}).String(), false)
		}(i)
	}
	wg.Add(2)
	go func() { defer wg.Done(); _ = store.Reset() }()
	go func() { defer wg.Done(); _ = store.Close() }()
	wg.Wait()
}

type failingFakeIPStorage struct {
	*MemoryStorage
	failStore atomic.Bool
}

func (s *failingFakeIPStorage) FakeIPStore(address netip.Addr, domain string) error {
	if s.failStore.Load() {
		return errors.New("simulated disk full")
	}
	return s.MemoryStorage.FakeIPStore(address, domain)
}

func TestStoreCreateStorageErrorDoesNotAdvancePool(t *testing.T) {
	store, err := NewStore(context.Background(), logger.NOP(), netip.MustParsePrefix("198.18.0.0/24"), netip.Prefix{})
	if err != nil {
		t.Fatal(err)
	}
	if err := store.Start(); err != nil {
		t.Fatal(err)
	}
	storage := &failingFakeIPStorage{MemoryStorage: NewMemoryStorage()}
	storage.failStore.Store(true)
	store.storage = storage

	initialCurrent := store.inet4.current
	addr, err := store.Create("fail.example", false)
	if err == nil {
		t.Fatalf("expected error from Create when FakeIPStore fails, got addr=%s", addr)
	}
	if addr.IsValid() {
		t.Fatalf("expected invalid addr on error, got %s", addr)
	}
	if store.inet4.current != initialCurrent {
		t.Fatalf("pool.current advanced on failed FakeIPStore: got %s, want %s", store.inet4.current, initialCurrent)
	}
	if store.inet4.reservedCount != store.inet4.reservedStep {
		t.Fatalf("pool.reservedCount decremented on failed FakeIPStore: got %d, want %d", store.inet4.reservedCount, store.inet4.reservedStep)
	}

	// Once storage recovers, the exact same next address is allocated and persisted.
	storage.failStore.Store(false)
	wantNext := store.inet4.next(initialCurrent)
	addr, err = store.Create("ok.example", false)
	if err != nil {
		t.Fatalf("Create after recovery: %v", err)
	}
	if addr != wantNext {
		t.Fatalf("allocated %s, want %s", addr, wantNext)
	}
	if dom, ok := store.Lookup(addr); !ok || dom != "ok.example" {
		t.Fatalf("Lookup(%s) = (%q, %v), want ok.example", addr, dom, ok)
	}
}

type blockingSaveMetadataStorage struct {
	*MemoryStorage
	entered chan struct{}
	release chan struct{}
	calls   atomic.Int32
	err     error
}

func (s *blockingSaveMetadataStorage) FakeIPSaveMetadata(metadata *adapter.FakeIPMetadata) error {
	s.calls.Add(1)
	close(s.entered)
	<-s.release
	_ = s.MemoryStorage.FakeIPSaveMetadata(metadata)
	return s.err
}

func TestStoreConcurrentCloseWaitsForSaveMetadataAndPropagatesError(t *testing.T) {
	store, err := NewStore(context.Background(), logger.NOP(), netip.MustParsePrefix("198.18.0.0/24"), netip.Prefix{})
	if err != nil {
		t.Fatal(err)
	}
	if err := store.Start(); err != nil {
		t.Fatal(err)
	}

	sentinel := errors.New("save metadata failed")
	storage := &blockingSaveMetadataStorage{
		MemoryStorage: NewMemoryStorage(),
		entered:       make(chan struct{}),
		release:       make(chan struct{}),
		err:           sentinel,
	}
	store.storage = storage

	const callers = 4
	errCh := make(chan error, callers)
	var wg sync.WaitGroup
	for range callers {
		wg.Add(1)
		go func() {
			defer wg.Done()
			errCh <- store.Close()
		}()
	}

	select {
	case <-storage.entered:
	case <-time.After(2 * time.Second):
		t.Fatal("FakeIPSaveMetadata did not start")
	}

	select {
	case err := <-errCh:
		t.Fatalf("concurrent Store.Close() returned early with %v", err)
	case <-time.After(50 * time.Millisecond):
	}

	close(storage.release)
	wg.Wait()
	close(errCh)

	if got := storage.calls.Load(); got != 1 {
		t.Fatalf("FakeIPSaveMetadata called %d times, want 1", got)
	}
	for err := range errCh {
		if !errors.Is(err, sentinel) {
			t.Fatalf("Close() err = %v, want %v", err, sentinel)
		}
	}
}

type persistentFakeIPStorage struct {
	adapter.CacheFile
	mem      *MemoryStorage
	mu       sync.Mutex
	metadata *adapter.FakeIPMetadata
}

func newPersistentFakeIPStorage() *persistentFakeIPStorage {
	return &persistentFakeIPStorage{mem: NewMemoryStorage()}
}

func (s *persistentFakeIPStorage) StoreFakeIP() bool { return true }

func (s *persistentFakeIPStorage) FakeIPMetadata() *adapter.FakeIPMetadata {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.metadata == nil {
		return nil
	}
	cp := *s.metadata
	return &cp
}

func (s *persistentFakeIPStorage) FakeIPSaveMetadata(metadata *adapter.FakeIPMetadata) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if metadata == nil {
		s.metadata = nil
		return nil
	}
	cp := *metadata
	s.metadata = &cp
	return nil
}

func (s *persistentFakeIPStorage) FakeIPReserve(metadata *adapter.FakeIPMetadata, current netip.Addr, reservedEnd netip.Addr) error {
	return s.FakeIPSaveMetadata(metadata)
}

func (s *persistentFakeIPStorage) FakeIPStore(address netip.Addr, domain string) error {
	return s.mem.FakeIPStore(address, domain)
}

func (s *persistentFakeIPStorage) FakeIPStoreAsync(address netip.Addr, domain string, logger logger.Logger) {
	s.mem.FakeIPStoreAsync(address, domain, logger)
}

func (s *persistentFakeIPStorage) FakeIPLoad(address netip.Addr) (string, bool) {
	return s.mem.FakeIPLoad(address)
}

func (s *persistentFakeIPStorage) FakeIPLoadDomain(domain string, isIPv6 bool) (netip.Addr, bool) {
	return s.mem.FakeIPLoadDomain(domain, isIPv6)
}

func (s *persistentFakeIPStorage) FakeIPResetFamilies(metadata *adapter.FakeIPMetadata, reset4, reset6 bool) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.mem.addressAccess.Lock()
	defer s.mem.addressAccess.Unlock()
	s.mem.domainAccess.Lock()
	defer s.mem.domainAccess.Unlock()
	if reset4 {
		clear(s.mem.domainCache4)
	}
	if reset6 {
		clear(s.mem.domainCache6)
	}
	for address := range s.mem.addressCache {
		if address.Is4() && reset4 || address.Is6() && reset6 {
			delete(s.mem.addressCache, address)
		}
	}
	cp := *metadata
	s.metadata = &cp
	return nil
}

func (s *persistentFakeIPStorage) FakeIPReset() error {
	s.mu.Lock()
	s.metadata = nil
	s.mu.Unlock()
	return s.mem.FakeIPReset()
}

func TestStoreCrossSessionDisabledReenabledRangeRejectsStaleEntries(t *testing.T) {
	v4Range := netip.MustParsePrefix("198.18.0.0/15")
	v6Range1 := netip.MustParsePrefix("fc00::/18")
	v6Range3 := netip.MustParsePrefix("fd00::/18")

	backing := newPersistentFakeIPStorage()
	ctx := service.ContextWith[adapter.CacheFile](context.Background(), backing)

	// Session 1: IPv4 + fc00::/18
	s1, err := NewStore(ctx, logger.NOP(), v4Range, v6Range1)
	if err != nil {
		t.Fatalf("Session 1 NewStore: %v", err)
	}
	if err := s1.Start(); err != nil {
		t.Fatalf("Session 1 Start: %v", err)
	}
	v4Addr1, err := s1.Create("cross-session.example", false)
	if err != nil || !v4Range.Contains(v4Addr1) {
		t.Fatalf("Session 1 Create v4 = (%s, %v)", v4Addr1, err)
	}
	v6Addr1, err := s1.Create("cross-session.example", true)
	if err != nil || !v6Range1.Contains(v6Addr1) {
		t.Fatalf("Session 1 Create v6 = (%s, %v)", v6Addr1, err)
	}
	if err := s1.Close(); err != nil {
		t.Fatalf("Session 1 Close: %v", err)
	}

	// Session 2: IPv4 only (IPv6 disabled)
	s2, err := NewStore(ctx, logger.NOP(), v4Range, netip.Prefix{})
	if err != nil {
		t.Fatalf("Session 2 NewStore: %v", err)
	}
	if err := s2.Start(); err != nil {
		t.Fatalf("Session 2 Start: %v", err)
	}
	// IPv4 from Session 1 must still resolve, while IPv6 Create and Lookup must reject stale fc00::/18!
	if dom, ok := s2.Lookup(v4Addr1); !ok || dom != "cross-session.example" {
		t.Fatalf("Session 2 Lookup(v4) = (%q, %v), want cross-session.example", dom, ok)
	}
	if _, err := s2.Create("cross-session.example", true); err == nil {
		t.Fatal("Session 2 Create(v6) unexpectedly succeeded while IPv6 FakeIP range is disabled")
	}
	if dom, ok := s2.Lookup(v6Addr1); ok {
		t.Fatalf("Session 2 Lookup(stale fc00::) = (%q, true), want rejected", dom)
	}
	if err := s2.Close(); err != nil {
		t.Fatalf("Session 2 Close: %v", err)
	}

	// Session 3: IPv4 + fd00::/18
	s3, err := NewStore(ctx, logger.NOP(), v4Range, v6Range3)
	if err != nil {
		t.Fatalf("Session 3 NewStore: %v", err)
	}
	if err := s3.Start(); err != nil {
		t.Fatalf("Session 3 Start: %v", err)
	}
	v6Addr3, err := s3.Create("cross-session.example", true)
	if err != nil {
		t.Fatalf("Session 3 Create v6: %v", err)
	}
	if !v6Range3.Contains(v6Addr3) {
		t.Fatalf("Session 3 allocated %s outside %s", v6Addr3, v6Range3)
	}
	if dom, ok := s3.Lookup(v6Addr3); !ok || dom != "cross-session.example" {
		t.Fatalf("Session 3 Lookup(%s) = (%q, %v), want cross-session.example", v6Addr3, dom, ok)
	}
	if dom, ok := s3.Lookup(v6Addr1); ok {
		t.Fatalf("Session 3 Lookup(stale %s) = (%q, true), want rejected", v6Addr1, dom)
	}

	// Also inject a stale out-of-range fc00:: entry directly into storage while s3 is active
	// to verify Create() and Lookup() range-check both fast-path and locked-path domain hits.
	staleInjected := netip.MustParseAddr("fc00::dead")
	_ = backing.FakeIPStore(staleInjected, "injected.example")
	if dom, ok := s3.Lookup(staleInjected); ok {
		t.Fatalf("Lookup(staleInjected) = (%q, true), want rejected", dom)
	}
	freshV6, err := s3.Create("injected.example", true)
	if err != nil || !v6Range3.Contains(freshV6) {
		t.Fatalf("Create(injected.example) = (%s, %v), want address in %s", freshV6, err, v6Range3)
	}
	if err := s3.Close(); err != nil {
		t.Fatalf("Session 3 Close: %v", err)
	}
}
