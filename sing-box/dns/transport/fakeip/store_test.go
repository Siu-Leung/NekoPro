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
)

func TestStoreConcurrentCreateAllocatesUniqueReversibleAddresses(t *testing.T) {
	store, err := NewStore(context.Background(), nil, netip.MustParsePrefix("198.18.0.0/16"), netip.MustParsePrefix("2001:db8:1::/112"))
	if err != nil { t.Fatal(err) }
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
	if err != nil { t.Fatal(err) }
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
