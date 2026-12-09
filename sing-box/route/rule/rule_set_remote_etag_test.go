package rule

import (
	"context"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

type testHTTPTransport struct {
	*http.Transport
}

func (t *testHTTPTransport) Reset() {
	t.CloseIdleConnections()
}

type testHTTPClientManager struct {
	transport adapter.HTTPTransport
}

func (m *testHTTPClientManager) ResolveTransport(ctx context.Context, logger logger.ContextLogger, options option.HTTPClientOptions) (adapter.HTTPTransport, error) {
	return m.transport, nil
}

func (m *testHTTPClientManager) DefaultTransport() adapter.HTTPTransport {
	return m.transport
}

func (m *testHTTPClientManager) ResetNetwork() {}

type memRuleSetCacheFile struct {
	adapter.CacheFile
	mu   sync.Mutex
	sets map[string]*adapter.SavedBinary
}

func newMemRuleSetCacheFile() *memRuleSetCacheFile {
	return &memRuleSetCacheFile{
		sets: make(map[string]*adapter.SavedBinary),
	}
}

func (c *memRuleSetCacheFile) LoadRuleSet(tag string) *adapter.SavedBinary {
	c.mu.Lock()
	defer c.mu.Unlock()
	saved, ok := c.sets[tag]
	if !ok || saved == nil {
		return nil
	}
	raw, err := saved.MarshalBinary()
	if err != nil {
		return nil
	}
	var copySet adapter.SavedBinary
	if err := copySet.UnmarshalBinary(raw); err != nil {
		return nil
	}
	return &copySet
}

func (c *memRuleSetCacheFile) SaveRuleSet(tag string, set *adapter.SavedBinary) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	raw, err := set.MarshalBinary()
	if err != nil {
		return err
	}
	var copySet adapter.SavedBinary
	if err := copySet.UnmarshalBinary(raw); err != nil {
		return err
	}
	c.sets[tag] = &copySet
	return nil
}

func TestRemoteRuleSetClearsStaleETagOn200WithoutETagHeader(t *testing.T) {
	const (
		v1JSON = `{"version":1,"rules":[{"domain":["v1.example.com"]}]}`
		v2JSON = `{"version":1,"rules":[{"domain":["v2.example.com"]}]}`
	)

	var (
		mu             sync.Mutex
		step           int
		seenIfNoneMatch []string
	)

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		step++
		currentStep := step
		ifNoneMatch := r.Header.Get("If-None-Match")
		seenIfNoneMatch = append(seenIfNoneMatch, ifNoneMatch)
		mu.Unlock()

		switch currentStep {
		case 1:
			// Step 1: v1 with ETag "etag-a"
			w.Header().Set("ETag", `"etag-a"`)
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(v1JSON))
		case 2:
			// Step 2: v2 200 OK WITHOUT any ETag header
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(v2JSON))
		default:
			// Step 3+: server rolled back to v1 with ETag "etag-a"; honors If-None-Match == "etag-a" with 304
			if ifNoneMatch == `"etag-a"` {
				w.WriteHeader(http.StatusNotModified)
				return
			}
			w.Header().Set("ETag", `"etag-a"`)
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(v1JSON))
		}
	}))
	defer srv.Close()

	cacheFile := newMemRuleSetCacheFile()
	newCtx := func() context.Context {
		ctx := service.ContextWithDefaultRegistry(context.Background())
		service.MustRegister[adapter.HTTPClientManager](ctx, &testHTTPClientManager{
			transport: &testHTTPTransport{Transport: &http.Transport{}},
		})
		service.MustRegister[adapter.CacheFile](ctx, cacheFile)
		return ctx
	}

	opts := option.RuleSet{
		Type:   C.RuleSetTypeRemote,
		Format: C.RuleSetFormatSource,
		RemoteOptions: option.RemoteRuleSet{
			URL: srv.URL + "/rules.json",
		},
	}

	ctx := newCtx()
	rs, err := NewRemoteRuleSet(ctx, log.NewNOPFactory().Logger(), "corp-rules", opts)
	if err != nil {
		t.Fatalf("NewRemoteRuleSet: %v", err)
	}
	defer rs.Close()
	rs.IncRef()

	startCtx := adapter.NewHTTPStartContext()
	defer startCtx.Close()

	// Fetch 1 (initial StartContext): loads v1 with ETag "etag-a".
	if err := rs.StartContext(ctx, startCtx); err != nil {
		t.Fatalf("StartContext: %v", err)
	}
	v1Meta := adapter.InboundContext{Destination: M.ParseSocksaddrHostPort("v1.example.com", 443)}
	v2Meta := adapter.InboundContext{Destination: M.ParseSocksaddrHostPort("v2.example.com", 443)}
	if !rs.Match(&v1Meta) || rs.Match(&v2Meta) {
		t.Fatal("after step 1, expected v1 to match and v2 not to match")
	}
	if saved := cacheFile.LoadRuleSet("corp-rules"); saved == nil || saved.LastEtag != `"etag-a"` {
		t.Fatalf("after step 1, cached LastEtag = %v, want \"etag-a\"", saved)
	}

	// Fetch 2: 200 OK with v2 and NO ETag header -> must clear lastEtag in memory and in saved binary cache.
	if err := rs.fetch(ctx, false); err != nil {
		t.Fatalf("step 2 fetch: %v", err)
	}
	if rs.Match(&v1Meta) || !rs.Match(&v2Meta) {
		t.Fatal("after step 2, expected v2 to match and v1 not to match")
	}
	if saved := cacheFile.LoadRuleSet("corp-rules"); saved == nil || saved.LastEtag != "" {
		t.Fatalf("after step 2, expected cached LastEtag cleared to empty string, got %+v", saved)
	}

	// Also verify a fresh RemoteRuleSet restoring from cacheFile loads empty LastEtag cleanly and fetches v1 on update!
	ctxReload := newCtx()
	rsReload, err := NewRemoteRuleSet(ctxReload, log.NewNOPFactory().Logger(), "corp-rules", opts)
	if err != nil {
		t.Fatalf("NewRemoteRuleSet reload: %v", err)
	}
	defer rsReload.Close()
	rsReload.IncRef()
	if err := rsReload.StartContext(ctxReload, startCtx); err != nil {
		t.Fatalf("StartContext reload: %v", err)
	}
	if !rsReload.Match(&v2Meta) {
		t.Fatal("reloaded rule-set should restore cached v2 before step 3 fetch")
	}

	// Fetch 3 on in-memory rs: must send NO If-None-Match, receive 200 OK, and match v1 instead of stale v2.
	if err := rs.fetch(ctx, false); err != nil {
		t.Fatalf("step 3 fetch: %v", err)
	}
	if !rs.Match(&v1Meta) || rs.Match(&v2Meta) {
		t.Fatal("after step 3 rollback, expected v1 to match and stale v2 NOT to match")
	}

	// Fetch 4 on cache-reloaded rsReload: must ALSO send NO If-None-Match, receive 200 OK, and match v1.
	if err := rsReload.fetch(ctxReload, false); err != nil {
		t.Fatalf("step 4 reloaded fetch: %v", err)
	}
	if !rsReload.Match(&v1Meta) || rsReload.Match(&v2Meta) {
		t.Fatal("after step 4 reloaded fetch, expected v1 to match and stale v2 NOT to match")
	}

	mu.Lock()
	gotHeaders := append([]string(nil), seenIfNoneMatch...)
	mu.Unlock()

	wantHeaders := []string{"", `"etag-a"`, "", ""}
	if len(gotHeaders) != len(wantHeaders) {
		t.Fatalf("request count = %d (%v), want %d (%v)", len(gotHeaders), gotHeaders, len(wantHeaders), wantHeaders)
	}
	for i := range wantHeaders {
		if gotHeaders[i] != wantHeaders[i] {
			t.Fatalf("request[%d] If-None-Match = %q, want %q", i, gotHeaders[i], wantHeaders[i])
		}
	}
}
