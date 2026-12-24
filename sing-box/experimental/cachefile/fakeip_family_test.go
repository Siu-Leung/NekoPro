package cachefile

import (
	"context"
	"net/netip"
	"path/filepath"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/dns/transport/fakeip"
	"github.com/sagernet/sing/common/logger"
	"github.com/sagernet/sing/service"
)

func TestFakeIPFamilyRestart(t *testing.T) {
	original := [2]netip.Prefix{netip.MustParsePrefix("198.18.0.0/15"), netip.MustParsePrefix("fc00::/18")}
	disabled := netip.Prefix{}
	for _, tc := range []struct {
		name   string
		middle [2]netip.Prefix
		legacy bool
	}{
		{name: "unchanged", middle: original},
		{name: "disable IPv4", middle: [2]netip.Prefix{disabled, original[1]}},
		{name: "disable IPv6", middle: [2]netip.Prefix{original[0], disabled}},
		{name: "change IPv6 prefix", middle: [2]netip.Prefix{original[0], netip.MustParsePrefix("fd00::/18")}},
		{name: "legacy disabled IPv4", middle: [2]netip.Prefix{disabled, original[1]}, legacy: true},
		{name: "legacy disabled IPv6", middle: [2]netip.Prefix{original[0], disabled}, legacy: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			const firstDomain = "first.example"
			const secondDomain = "second.example"
			path := filepath.Join(t.TempDir(), "cache.db")
			session := func(prefixes [2]netip.Prefix, run func(*CacheFile, *fakeip.Store)) {
				t.Helper()
				cache, closeDB := openTestCacheFile(t, path, "family-test", true)
				defer closeDB()
				ctx := service.ContextWith[adapter.CacheFile](context.Background(), cache)
				store, err := fakeip.NewStore(ctx, logger.NOP(), prefixes[0], prefixes[1])
				if err != nil {
					t.Fatal(err)
				}
				if err := store.Start(); err != nil {
					t.Fatal(err)
				}
				defer func() {
					if err := store.Close(); err != nil {
						t.Error(err)
					}
				}()
				run(cache, store)
			}
			allocate := func(store *fakeip.Store, domain string, v6 bool) netip.Addr {
				t.Helper()
				addr, err := store.Create(domain, v6)
				if err != nil || !addr.IsValid() {
					t.Fatalf("Create(%q, IPv6=%v) = (%v, %v)", domain, v6, addr, err)
				}
				if owner, ok := store.Lookup(addr); !ok || owner != domain {
					t.Fatalf("Lookup(%v) = (%q, %v), want %q", addr, owner, ok, domain)
				}
				return addr
			}
			assertUnmapped := func(cache *CacheFile, addr netip.Addr, domain string, v6 bool) {
				t.Helper()
				if owner, ok := cache.FakeIPLoad(addr); ok {
					t.Fatalf("stale reverse mapping %s -> %q", addr, owner)
				}
				if got, ok := cache.FakeIPLoadDomain(domain, v6); ok {
					t.Fatalf("stale forward mapping %q -> %s", domain, got)
				}
			}

			var initial, middle, first, second [2]netip.Addr
			session(original, func(_ *CacheFile, store *fakeip.Store) {
				for i := range initial {
					initial[i] = allocate(store, firstDomain, i == 1)
				}
			})
			if tc.legacy {
				// Emulate old cache metadata written on disable, leaving old rows.
				func() {
					cache, closeDB := openTestCacheFile(t, path, "family-test", true)
					defer closeDB()
					meta := cache.FakeIPMetadata()
					if !tc.middle[0].IsValid() {
						meta.Inet4Range, meta.Inet4Current = disabled, netip.Addr{}
					} else {
						meta.Inet6Range, meta.Inet6Current = disabled, netip.Addr{}
					}
					if err := cache.FakeIPSaveMetadata(meta); err != nil {
						t.Fatal(err)
					}
				}()
			} else {
				session(tc.middle, func(cache *CacheFile, store *fakeip.Store) {
					for i := range initial {
						v6 := i == 1
						if tc.middle[i] != original[i] {
							assertUnmapped(cache, initial[i], firstDomain, v6)
						}
						if !tc.middle[i].IsValid() {
							if _, err := store.Create(firstDomain, v6); err == nil {
								t.Fatal("disabled family unexpectedly allocated")
							}
							continue
						}
						middle[i] = allocate(store, firstDomain, v6)
						if tc.middle[i] == original[i] && middle[i] != initial[i] {
							t.Fatal("continuously enabled family lost its mapping")
						}
					}
				})
			}
			session(original, func(cache *CacheFile, store *fakeip.Store) {
				for i := range initial {
					v6 := i == 1
					if tc.middle[i] != original[i] {
						assertUnmapped(cache, initial[i], firstDomain, v6)
						if middle[i].IsValid() {
							assertUnmapped(cache, middle[i], firstDomain, v6)
						}
					}
					first[i] = allocate(store, firstDomain, v6)
					if tc.middle[i] == original[i] && first[i] != initial[i] {
						t.Fatal("continuously enabled family lost its mapping")
					}
					second[i] = allocate(store, secondDomain, v6)
					if owner, ok := store.Lookup(first[i]); first[i] == second[i] || !ok || owner != firstDomain {
						t.Fatalf("IPv6=%v: %s and %s must be distinct and reversible; first owner %q", v6, first[i], second[i], owner)
					}
				}
			})
			session(original, func(_ *CacheFile, store *fakeip.Store) {
				for i := range initial {
					v6 := i == 1
					if allocate(store, firstDomain, v6) != first[i] || allocate(store, secondDomain, v6) != second[i] {
						t.Fatal("normal restart changed a stored mapping")
					}
					third := allocate(store, "third.example", v6)
					if third == first[i] || third == second[i] {
						t.Fatal("normal restart lost the cursor")
					}
				}
			})
		})
	}
}
