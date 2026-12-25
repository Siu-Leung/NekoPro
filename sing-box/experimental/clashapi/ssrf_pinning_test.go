package clashapi

import (
	"bufio"
	"context"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/urltest"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/group"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

func TestIsDisallowedExternalUIIPMatrix(t *testing.T) {
	tests := []struct {
		addr       string
		disallowed bool
	}{
		// Publicly routable addresses.
		{"1.1.1.1", false},
		{"8.8.8.8", false},
		{"2606:4700:4700::1111", false},
		{"64:ff9b::1.1.1.1", false},
		{"2002:0101:0101::1", false},
		// IPv4 private / reserved / documentation / CGNAT / FakeIP.
		{"0.0.0.1", true},
		{"10.0.0.1", true},
		{"100.64.0.1", true},
		{"127.0.0.1", true},
		{"169.254.169.254", true},
		{"172.16.0.1", true},
		{"192.0.0.1", true},
		{"192.0.2.1", true},
		{"192.168.1.1", true},
		{"198.18.0.1", true},
		{"198.51.100.1", true},
		{"203.0.113.1", true},
		{"240.0.0.1", true},
		// IPv6 transition, NAT64, 6to4, Teredo, site-local, discard, documentation.
		{"::1", true},
		{"::127.0.0.1", true},
		{"::ffff:127.0.0.1", true},
		{"64:ff9b::127.0.0.1", true},
		{"64:ff9b::169.254.169.254", true},
		{"64:ff9b::10.0.0.1", true},
		{"64:ff9b:1::1.1.1.1", true},
		{"2002:7f00:0001::1", true},
		{"2002:0a00:0001::1", true},
		{"2002:a9fe:a9fe::1", true},
		// Teredo with obfuscated client IPv4 127.0.0.1 (~0x7f000001 = 0x80fffffe).
		{"2001:0000:4136:e378:8000:63bf:80ff:fffe", true},
		{"fec0::1", true},
		{"100::1", true},
		{"2001:db8::1", true},
		{"fc00::1", true},
		{"fe80::1", true},
	}
	for _, tt := range tests {
		addr := netip.MustParseAddr(tt.addr)
		if got := isDisallowedExternalUIIP(addr); got != tt.disallowed {
			t.Errorf("isDisallowedExternalUIIP(%s) = %v, want %v", tt.addr, got, tt.disallowed)
		}
	}
}

func TestDelayTestDirectOutboundPinsValidatedPublicIP(t *testing.T) {
	ctx := service.ContextWithDefaultRegistry(context.Background())
	history := urltest.NewHistoryStorage()
	service.MustRegisterPtr(ctx, history)
	dnsMgr := &fakeDNSTransportMgrForSSRF{tr: &fakeDNSTransportForSSRF{typ: C.DNSTypeHTTPS, tag: "dns-remote"}}
	service.MustRegister[adapter.DNSTransportManager](ctx, dnsMgr)

	dialed := make(chan M.Socksaddr, 4)
	directNode := &testDialerOutbound{
		Adapter: outbound.NewAdapter(C.TypeDirect, "direct", []string{N.NetworkTCP, N.NetworkUDP}, nil),
		dialFn: func(_ context.Context, _ string, destination M.Socksaddr) (net.Conn, error) {
			dialed <- destination
			caller, responder := net.Pipe()
			go func() {
				defer responder.Close()
				if req, err := http.ReadRequest(bufio.NewReader(responder)); err == nil {
					req.Body.Close()
					_, _ = fmt.Fprint(responder, "HTTP/1.1 204 No Content\r\nContent-Length: 0\r\n\r\n")
				}
			}()
			return caller, nil
		},
	}

	mgr := newFakeDelayOutboundManager(directNode, directNode)
	service.MustRegister[adapter.OutboundManager](ctx, mgr)

	selAdapter, err := group.NewSelector(ctx, nil, log.NewNOPFactory().Logger(), "Proxy", option.SelectorOutboundOptions{
		Outbounds: []string{"direct"},
		Default:   "direct",
	})
	if err != nil {
		t.Fatal(err)
	}
	selector := selAdapter.(*group.Selector)
	if err := selector.Start(adapter.StartStateStart, nil); err != nil {
		t.Fatal(err)
	}
	mgr.list = append(mgr.list, selector)
	mgr.byTag[selector.Tag()] = selector

	srv := &Server{
		ctx:            ctx,
		outbound:       mgr,
		dnsRouter:      &fakeDNSRouterForSSRF{answers: map[string][]netip.Addr{"rebind.example": {netip.MustParseAddr("1.1.1.1")}}},
		urlTestHistory: history,
		logger:         log.NewNOPFactory().Logger(),
	}

	escaped := url.QueryEscape("http://rebind.example/generate_204")

	// 1. /proxies/direct/delay must dial pinned 1.1.1.1:80, NEVER FQDN rebind.example:80.
	recP := httptest.NewRecorder()
	proxyRouter(srv, nil).ServeHTTP(recP, httptest.NewRequest(http.MethodGet, "/direct/delay?url="+escaped+"&timeout=2000", nil))
	if recP.Code != http.StatusOK {
		t.Fatalf("/proxies/direct/delay status = %d, body = %s", recP.Code, recP.Body.String())
	}
	dstP := <-dialed
	if !dstP.IsIP() || dstP.Addr != netip.MustParseAddr("1.1.1.1") {
		t.Fatalf("/proxies/direct/delay dialed %s (isIP=%v), want pinned 1.1.1.1", dstP, dstP.IsIP())
	}

	// 2. /group/Proxy/delay must also dial pinned 1.1.1.1:80 for direct member.
	recG := httptest.NewRecorder()
	groupRouter(srv).ServeHTTP(recG, httptest.NewRequest(http.MethodGet, "/Proxy/delay?url="+escaped+"&timeout=2000", nil))
	if recG.Code != http.StatusOK {
		t.Fatalf("/group/Proxy/delay status = %d, body = %s", recG.Code, recG.Body.String())
	}
	dstG := <-dialed
	if !dstG.IsIP() || dstG.Addr != netip.MustParseAddr("1.1.1.1") {
		t.Fatalf("/group/Proxy/delay dialed %s (isIP=%v), want pinned 1.1.1.1", dstG, dstG.IsIP())
	}
}
