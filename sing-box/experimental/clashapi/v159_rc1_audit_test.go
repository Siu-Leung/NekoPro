package clashapi

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"strings"
	"testing"

	"github.com/go-chi/chi/v5"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/urltest"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/group"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

type fakeDNSRouterForSSRF struct {
	adapter.DNSRouter
	answers map[string][]netip.Addr
}

func (f *fakeDNSRouterForSSRF) Lookup(ctx context.Context, domain string, options adapter.DNSQueryOptions) ([]netip.Addr, error) {
	return f.answers[domain], nil
}

type fakeDNSTransportForSSRF struct {
	adapter.DNSTransport
	typ string
	tag string
}

func (f *fakeDNSTransportForSSRF) Type() string { return f.typ }
func (f *fakeDNSTransportForSSRF) Tag() string  { return f.tag }

type fakeDNSTransportMgrForSSRF struct {
	adapter.DNSTransportManager
	tr adapter.DNSTransport
}

func (m *fakeDNSTransportMgrForSSRF) Default() adapter.DNSTransport { return m.tr }
func (m *fakeDNSTransportMgrForSSRF) Transport(tag string) (adapter.DNSTransport, bool) {
	if m.tr != nil && m.tr.Tag() == tag {
		return m.tr, true
	}
	return nil, false
}
func (m *fakeDNSTransportMgrForSSRF) Transports() []adapter.DNSTransport {
	return []adapter.DNSTransport{m.tr}
}

func TestV159DelayEndpointsRejectPrivateAndInvalidURLs(t *testing.T) {
	ctx := service.ContextWithDefaultRegistry(context.Background())
	history := urltest.NewHistoryStorage()
	service.MustRegisterPtr(ctx, history)

	node := newTestDialerOutbound("node-a", func(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
		t.Errorf("dialer must not be called for rejected URL target %s", destination)
		return nil, net.ErrClosed
	})
	mgr := newFakeDelayOutboundManager(node, node)
	service.MustRegister[adapter.OutboundManager](ctx, mgr)

	selAdapter, err := group.NewSelector(ctx, nil, log.NewNOPFactory().Logger(), "Proxy", option.SelectorOutboundOptions{
		Outbounds: []string{"node-a"},
		Default:   "node-a",
	})
	if err != nil {
		t.Fatalf("NewSelector: %v", err)
	}
	selector := selAdapter.(*group.Selector)
	if err := selector.Start(adapter.StartStateStart, nil); err != nil {
		t.Fatalf("selector.Start: %v", err)
	}
	mgr.list = append(mgr.list, selector)
	mgr.byTag[selector.Tag()] = selector

	srv := &Server{
		ctx:            ctx,
		outbound:       mgr,
		urlTestHistory: history,
		logger:         log.NewNOPFactory().Logger(),
	}
	pRouter := proxyRouter(srv, nil)
	gRouter := groupRouter(srv)

	badURLs := []string{
		"http://127.0.0.1:8080/secret",
		"http://[::1]:9090/",
		"http://169.254.169.254/latest/meta-data/",
		"http://10.0.0.1/",
		"http://localhost:8080/",
		"http://printer.local/",
		"http://metadata.internal/",
		"file:///etc/passwd",
		"http://user:pass@cp.cloudflare.com/",
	}
	for _, raw := range badURLs {
		escaped := url.QueryEscape(raw)
		rec := httptest.NewRecorder()
		req := httptest.NewRequest(http.MethodGet, "/node-a/delay?url="+escaped+"&timeout=2000", nil)
		pRouter.ServeHTTP(rec, req)
		if rec.Code != http.StatusBadRequest {
			t.Fatalf("/proxies/node-a/delay url=%q: got status %d, want 400 (body=%s)", raw, rec.Code, rec.Body.String())
		}

		recG := httptest.NewRecorder()
		reqG := httptest.NewRequest(http.MethodGet, "/Proxy/delay?url="+escaped+"&timeout=2000", nil)
		gRouter.ServeHTTP(recG, reqG)
		if recG.Code != http.StatusBadRequest {
			t.Fatalf("/group/Proxy/delay url=%q: got status %d, want 400 (body=%s)", raw, recG.Code, recG.Body.String())
		}
	}
	if node.dials.Load() != 0 {
		t.Fatalf("expected 0 dials for rejected URLs, got %d", node.dials.Load())
	}
}

func TestV159DownloadExternalUIDetourBlocksLoopbackDNSResolution(t *testing.T) {
	ctx := service.ContextWithDefaultRegistry(context.Background())
	dnsMgr := &fakeDNSTransportMgrForSSRF{tr: &fakeDNSTransportForSSRF{typ: C.DNSTypeHTTPS, tag: "dns-remote"}}
	service.MustRegister[adapter.DNSTransportManager](ctx, dnsMgr)

	node := newTestDialerOutbound("proxy", func(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
		t.Errorf("detour dialer must not be invoked when host resolves to loopback: %s", destination)
		return nil, net.ErrClosed
	})
	mgr := newFakeDelayOutboundManager(node, node)

	srv := &Server{
		ctx:                   ctx,
		outbound:              mgr,
		dnsRouter:             &fakeDNSRouterForSSRF{answers: map[string][]netip.Addr{"evil.example": {netip.MustParseAddr("127.0.0.1")}}},
		externalUI:            t.TempDir(),
		externalUIDownloadURL: "https://evil.example/ui.zip",
		logger:                log.NewNOPFactory().Logger(),
	}
	err := srv.downloadExternalUI()
	if err == nil || !strings.Contains(err.Error(), "non-public IP") {
		t.Fatalf("expected non-public IP rejection error, got %v", err)
	}
	if node.dials.Load() != 0 {
		t.Fatalf("expected 0 dials on blocked detour resolution, got %d", node.dials.Load())
	}
}

func TestV159MetaMountRegistersDebugGCRoute(t *testing.T) {
	r := chi.NewRouter()
	s := &Server{logDebug: true}
	s.setupMetaAPI(r)

	rec := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodPut, "/gc", nil)
	r.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("PUT /gc with logDebug=true: got %d, want 200", rec.Code)
	}

	rNoDebug := chi.NewRouter()
	sNoDebug := &Server{logDebug: false}
	sNoDebug.setupMetaAPI(rNoDebug)
	rec2 := httptest.NewRecorder()
	rNoDebug.ServeHTTP(rec2, httptest.NewRequest(http.MethodPut, "/gc", nil))
	if rec2.Code != http.StatusNotFound {
		t.Fatalf("PUT /gc with logDebug=false: got %d, want 404", rec2.Code)
	}
}
