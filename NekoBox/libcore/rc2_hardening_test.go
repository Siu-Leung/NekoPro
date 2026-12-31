package libcore

import (
	"context"
	"crypto/tls"
	"encoding/base64"
	"fmt"
	"io"
	"libcore/ech"
	"libcore/netsafe"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
)

func TestAndroidBoxRejectsTorOutboundAndCaseFoldedTor(t *testing.T) {
	configs := []string{
		`{"outbounds":[{"type":"tor","tag":"proxy","executable_path":"/bin/true"}]}`,
		`{"outbounds":[{"type":"tor","tag":"proxy","Executable_Path":"/bin/true","Extra_Args":["--version"]}]}`,
	}
	for i, cfg := range configs {
		if b, err := NewSingBoxInstance(cfg, nil); err == nil {
			_ = b.Close()
			t.Fatalf("case %d: NewSingBoxInstance unexpectedly accepted tor outbound", i)
		}
		if b, err := NewTestSingBoxInstance(cfg, nil); err == nil {
			_ = b.Close()
			t.Fatalf("case %d: NewTestSingBoxInstance unexpectedly accepted tor outbound", i)
		}
	}
}

func TestAndroidBoxRejectsHostKeylessSSHOutbound(t *testing.T) {
	cfg := `{"outbounds":[{"type":"ssh","tag":"proxy","server":"1.2.3.4","server_port":22,"user":"root","password":"secret"}]}`
	if b, err := NewSingBoxInstance(cfg, nil); err == nil {
		_ = b.Close()
		t.Fatal("NewSingBoxInstance unexpectedly accepted host-keyless SSH outbound")
	}
	if b, err := NewTestSingBoxInstance(cfg, nil); err == nil {
		_ = b.Close()
		t.Fatal("NewTestSingBoxInstance unexpectedly accepted host-keyless SSH outbound")
	}
}

func TestRedirectPolicyBlocksZonedIPv6AndStripsSensitiveHeaders(t *testing.T) {
	zonedTargets := []string{
		"http://[::%25lo]:9090/secret",
		"https://[64:ff9b::127.0.0.1%25wlan0]/",
		"https://[2002:7f00:1::1%25lo]/",
		"https://[fec0::1%25wlan0]/",
	}
	for _, target := range zonedTargets {
		client := &http.Client{
			CheckRedirect: validateRedirectPolicy,
			Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
				if req.URL.Host == "origin.example" {
					return redirectResponse(req, target), nil
				}
				t.Fatalf("zoned IPv6 redirect target %s was not blocked", target)
				return nil, nil
			}),
		}
		resp, err := client.Get("https://origin.example/sub?token=supersecret")
		if err == nil {
			_ = resp.Body.Close()
			t.Fatalf("expected zoned redirect %s to fail", target)
		}
	}

	// Cross-origin redirect must strip Referer (with query token), Authorization, Cookie, and custom auth headers.
	var hop1Headers http.Header
	client := &http.Client{
		CheckRedirect: validateRedirectPolicy,
		Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
			if req.URL.Host == "origin.example" {
				return redirectResponse(req, "https://sub.origin.example/final"), nil
			}
			hop1Headers = req.Header.Clone()
			return &http.Response{StatusCode: http.StatusOK, Header: make(http.Header), Body: http.NoBody, Request: req}, nil
		}),
	}
	req, err := http.NewRequest(http.MethodGet, "https://origin.example/sub?token=topsecret", nil)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer topsecret")
	req.Header.Set("Cookie", "sid=secret")
	req.Header.Set("X-Api-Key", "custom-secret")
	req.Header.Set("User-Agent", "NekoBox-Test")
	resp, err := client.Do(req)
	if err != nil {
		t.Fatalf("cross-origin redirect failed: %v", err)
	}
	_ = resp.Body.Close()
	for _, forbidden := range []string{"Referer", "Authorization", "Cookie", "X-Api-Key"} {
		if got := hop1Headers.Get(forbidden); got != "" {
			t.Fatalf("header %s leaked across origin boundary: %q", forbidden, got)
		}
	}
	if hop1Headers.Get("User-Agent") != "NekoBox-Test" {
		t.Fatalf("expected safe User-Agent to survive redirect, got %q", hop1Headers.Get("User-Agent"))
	}
}

func TestTrySocks5FailsClosedOnPhase2RemoteRejection(t *testing.T) {
	var osDNSCalls atomic.Int32
	prevLookup := lookupIPAddrFunc
	lookupIPAddrFunc = func(ctx context.Context, host string) ([]net.IPAddr, error) {
		osDNSCalls.Add(1)
		return []net.IPAddr{{IP: net.ParseIP("93.184.216.34")}}, nil
	}
	t.Cleanup(func() { lookupIPAddrFunc = prevLookup })

	// Mock a live local SOCKS5 listener that completes Phase 1 greeting cleanly,
	// then rejects Phase 2 CONNECT with ReplyCodeGeneralFailure (0x01).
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
			go func(conn net.Conn) {
				defer conn.Close()
				buf := make([]byte, 256)
				if _, err := conn.Read(buf); err != nil {
					return
				}
				// Phase 1: no-auth accepted
				_, _ = conn.Write([]byte{0x05, 0x00})
				if _, err := conn.Read(buf); err != nil {
					return
				}
				// Phase 2: CONNECT rejected (general failure)
				_, _ = conn.Write([]byte{0x05, 0x01, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
			}(c)
		}
	}()

	for _, withH3 := range []bool{false, true} {
		client := NewHttpClient().(*httpClient)
		client.timeout = 2 * time.Second
		client.TrySocks5(socksPort)
		if withH3 {
			client.TryH3Direct()
		}
		req := client.NewRequest()
		if err := req.SetURL("http://origin.example/sub?token=secret"); err != nil {
			t.Fatal(err)
		}
		resp, execErr := req.Execute()
		if resp != nil {
			resp.Close()
		}
		if execErr == nil {
			t.Fatalf("withH3=%v: expected Phase-2 SOCKS5 rejection to fail closed", withH3)
		}
		if !strings.Contains(execErr.Error(), "socks5: request rejected") {
			t.Fatalf("withH3=%v: expected raw Phase-2 SOCKS5 error, got %v", withH3, execErr)
		}
		if osDNSCalls.Load() != 0 {
			t.Fatalf("withH3=%v: Phase-2 SOCKS5 failure leaked %d OS DNS lookups", withH3, osDNSCalls.Load())
		}
	}
}

func TestTrySocks5KeepAliveReusePinsMidRedirect(t *testing.T) {
	var osDNSCalls atomic.Int32
	prevLookup := lookupIPAddrFunc
	lookupIPAddrFunc = func(ctx context.Context, host string) ([]net.IPAddr, error) {
		osDNSCalls.Add(1)
		return []net.IPAddr{{IP: net.ParseIP("93.184.216.34")}}, nil
	}
	t.Cleanup(func() { lookupIPAddrFunc = prevLookup })

	var reqCount atomic.Int32
	originSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if reqCount.Add(1) == 1 {
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte("ok"))
			return
		}
		http.Redirect(w, r, "http://redirect-target.example/next", http.StatusFound)
	}))
	defer originSrv.Close()
	originAddr := originSrv.Listener.Addr().String()

	// SOCKS5 proxy accepts only one TCP tunnel (which stays alive via KeepAlive),
	// then closes the listener so hop 1 of request #2 sees a dead local SOCKS5 listener.
	socksLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	socksPort := int32(socksLn.Addr().(*net.TCPAddr).Port)
	go func() {
		c, acceptErr := socksLn.Accept()
		if acceptErr != nil {
			return
		}
		_ = socksLn.Close()
		defer c.Close()
		buf := make([]byte, 256)
		if _, err := c.Read(buf); err != nil {
			return
		}
		_, _ = c.Write([]byte{0x05, 0x00})
		if _, err := c.Read(buf); err != nil {
			return
		}
		upstream, dialErr := net.Dial("tcp", originAddr)
		if dialErr != nil {
			return
		}
		defer upstream.Close()
		_, _ = c.Write([]byte{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0})
		go func() { _, _ = io.Copy(upstream, c) }()
		_, _ = io.Copy(c, upstream)
	}()

	client := NewHttpClient()
	client.KeepAlive()
	client.TrySocks5(socksPort)
	defer client.Close()

	// Request #1 establishes the pooled SOCKS5 connection.
	r1 := client.NewRequest()
	if err := r1.SetURL("http://origin.example/first"); err != nil {
		t.Fatal(err)
	}
	resp1, err := r1.Execute()
	if err != nil {
		t.Fatalf("req1 failed: %v", err)
	}
	_, _ = resp1.GetContentString()
	resp1.Close()

	// Request #2 reuses the idle SOCKS5 connection without calling DialContext,
	// gets redirected cross-origin while SOCKS5 is now down, and MUST fail closed.
	r2 := client.NewRequest()
	if err := r2.SetURL("http://origin.example/second"); err != nil {
		t.Fatal(err)
	}
	resp2, err := r2.Execute()
	if resp2 != nil {
		resp2.Close()
	}
	if err == nil {
		t.Fatal("expected request #2 cross-origin redirect to fail closed when SOCKS5 died")
	}
	if osDNSCalls.Load() != 0 {
		t.Fatalf("KeepAlive reused SOCKS5 connection leaked %d OS DNS lookups on redirect", osDNSCalls.Load())
	}
}

func TestBoxProbeRejectsZonedAndIPv4CompatibleLiterals(t *testing.T) {
	for _, bad := range []string{"::%lo", "::1.1.1.1", "::10.0.0.1", "64:ff9b::127.0.0.1%wlan0"} {
		if isUsableLiteralAddr(netip.MustParseAddr(bad)) {
			t.Fatalf("isUsableLiteralAddr(%q) = true, want false", bad)
		}
	}
}

type fakeECHDNSTransport struct {
	adapter.DNSTransport
	lastQuery *mDNS.Msg
	answer    []mDNS.RR
	respFn    func(req *mDNS.Msg) *mDNS.Msg
	called    atomic.Int32
}

func (f *fakeECHDNSTransport) Exchange(_ context.Context, msg *mDNS.Msg) (*mDNS.Msg, error) {
	f.called.Add(1)
	f.lastQuery = msg.Copy()
	if f.respFn != nil {
		return f.respFn(msg), nil
	}
	resp := new(mDNS.Msg)
	resp.SetReply(msg)
	resp.Answer = f.answer
	return resp, nil
}

func TestECHRespectsTLS12MaxVersionPromotesTLS13AndChecksOwnerName(t *testing.T) {
	goodECH := base64.StdEncoding.EncodeToString([]byte("good-ech-config"))
	wrongECH := base64.StdEncoding.EncodeToString([]byte("wrong-owner-ech"))
	tr := &fakeECHDNSTransport{
		answer: []mDNS.RR{
			&mDNS.HTTPS{
				SVCB: mDNS.SVCB{
					Hdr:      mDNS.RR_Header{Name: "evil.example.", Rrtype: mDNS.TypeHTTPS, Class: mDNS.ClassINET, Ttl: 60},
					Priority: 1,
					Value:    []mDNS.SVCBKeyValue{&mDNS.SVCBECHConfig{ECH: []byte("wrong-owner-ech")}},
				},
			},
			&mDNS.HTTPS{
				SVCB: mDNS.SVCB{
					Hdr:      mDNS.RR_Header{Name: "target.example.", Rrtype: mDNS.TypeHTTPS, Class: mDNS.ClassINET, Ttl: 60},
					Priority: 10,
					Value:    []mDNS.SVCBKeyValue{&mDNS.SVCBECHConfig{ECH: []byte("lower-priority")}},
				},
			},
			&mDNS.HTTPS{
				SVCB: mDNS.SVCB{
					Hdr:      mDNS.RR_Header{Name: "target.example.", Rrtype: mDNS.TypeHTTPS, Class: mDNS.ClassINET, Ttl: 60},
					Priority: 2,
					Value:    []mDNS.SVCBKeyValue{&mDNS.SVCBECHConfig{ECH: []byte("good-ech-config")}},
				},
			},
		},
	}
	_ = goodECH
	_ = wrongECH

	// 1. PinnedTLS12 (MaxVersion = TLS 1.2) must skip ECH entirely.
	c1, c2 := net.Pipe()
	defer c1.Close()
	defer c2.Close()
	pinnedCfg := &tls.Config{MinVersion: tls.VersionTLS12, MaxVersion: tls.VersionTLS12}
	echPinned := ech.NewECHClientConfig("target.example", pinnedCfg, tr)
	if _, err := echPinned.Client(context.Background(), c1); err != nil {
		t.Fatalf("pinned TLS 1.2 Client failed: %v", err)
	}
	if tr.called.Load() != 0 || len(echPinned.Config.EncryptedClientHelloConfigList) != 0 {
		t.Fatalf("PinnedTLS12 must skip ECH lookup (calls=%d, echLen=%d)", tr.called.Load(), len(echPinned.Config.EncryptedClientHelloConfigList))
	}

	// 2. IP literal must skip ECH entirely.
	echIP := ech.NewECHClientConfig("1.1.1.1", &tls.Config{MinVersion: tls.VersionTLS12}, tr)
	if _, err := echIP.Client(context.Background(), c1); err != nil {
		t.Fatalf("IP literal Client failed: %v", err)
	}
	if tr.called.Load() != 0 {
		t.Fatalf("IP literal must skip ECH lookup, got %d calls", tr.called.Load())
	}

	// 3. ModernTLS (MinVersion = TLS 1.2, MaxVersion = 0) must verify owner name, pick priority 2, and promote MinVersion to TLS 1.3.
	modernCfg := &tls.Config{MinVersion: tls.VersionTLS12}
	echModern := ech.NewECHClientConfig("target.example", modernCfg, tr)
	if _, err := echModern.Client(context.Background(), c1); err != nil {
		t.Fatalf("ModernTLS Client failed: %v", err)
	}
	if string(echModern.Config.EncryptedClientHelloConfigList) != "good-ech-config" {
		t.Fatalf("unexpected ECH config list: %q", string(echModern.Config.EncryptedClientHelloConfigList))
	}
	if echModern.Config.MinVersion != tls.VersionTLS13 {
		t.Fatalf("expected MinVersion promoted to TLS 1.3 (0x%x), got 0x%x", tls.VersionTLS13, echModern.Config.MinVersion)
	}
	if tr.lastQuery == nil || tr.lastQuery.Id == 0 {
		t.Fatalf("expected non-zero DNS query ID in ECH lookup, got %v", tr.lastQuery)
	}
	if modernCfg.MinVersion != tls.VersionTLS12 {
		t.Fatalf("caller tls.Config was mutated")
	}
	_ = fmt.Sprintf("verified %v", time.Now())
}

func TestRound2RedirectNetsafeAndECHHardening(t *testing.T) {
	// 1. Cross-scheme http://127.0.0.1 -> https://127.0.0.1 is cross-origin and rejected.
	viaHTTP, _ := http.NewRequest("GET", "http://127.0.0.1/sub", nil)
	reqHTTPS, _ := http.NewRequest("GET", "https://127.0.0.1/admin", nil)
	if err := validateRedirectPolicy(reqHTTPS, []*http.Request{viaHTTP}); err == nil {
		t.Fatal("expected http://127.0.0.1 -> https://127.0.0.1 redirect to be blocked as cross-origin")
	}

	// 2. Explicit default port https://192.168.1.10:443 -> https://192.168.1.10 is same-origin.
	viaPort, _ := http.NewRequest("GET", "https://192.168.1.10:443/sub", nil)
	reqDefaultPort, _ := http.NewRequest("GET", "https://192.168.1.10/sub2", nil)
	if err := validateRedirectPolicy(reqDefaultPort, []*http.Request{viaPort}); err != nil {
		t.Fatalf("expected same-origin default port redirect to succeed, got %v", err)
	}

	// 3. Cross-origin 307/308 redirect carrying a non-empty request body must be rejected.
	viaPost, _ := http.NewRequest("POST", "https://a.example/upload", strings.NewReader("secret-body"))
	reqReplay, _ := http.NewRequest("POST", "https://b.example/steal", strings.NewReader("secret-body"))
	if err := validateRedirectPolicy(reqReplay, []*http.Request{viaPost}); err == nil {
		t.Fatal("expected cross-origin redirect with non-empty body to be rejected")
	}

	// 4. Malformed '%' bracketed hosts must be blocked by isForbiddenRedirectHost.
	for _, rawURL := range []string{"http://[::1%25]:80/", "http://[localhost%25lo]:80/"} {
		u, err := url.Parse(rawURL)
		if err != nil {
			continue
		}
		if !isForbiddenRedirectHost(strings.ToLower(strings.TrimSuffix(u.Hostname(), "."))) {
			t.Errorf("isForbiddenRedirectHost failed to block %q (hostname=%q)", rawURL, u.Hostname())
		}
	}

	// 5. Special-purpose non-globally-routable IP prefixes must be rejected by netsafe.IsPublicUnicast.
	for _, s := range []string{"::ffff:0:127.0.0.1", "2001::1", "2001:2::1", "2001:10::1", "2001:20::1", "3fff::1", "192.0.0.1"} {
		if netsafe.IsPublicUnicast(netip.MustParseAddr(s)) {
			t.Errorf("netsafe.IsPublicUnicast(%q) = true, want false", s)
		}
	}

	// 6. ECH follows CNAME chain and rejects AliasMode (Priority=0) and mismatched DNS response ID.
	goodECH := []byte("cname-ech-bytes")
	c1, c2 := net.Pipe()
	defer c1.Close()
	defer c2.Close()

	cnameTransport := &fakeECHDNSTransport{
		respFn: func(req *mDNS.Msg) *mDNS.Msg {
			resp := new(mDNS.Msg).SetReply(req)
			resp.Answer = []mDNS.RR{
				&mDNS.CNAME{
					Hdr:    mDNS.RR_Header{Name: "app.example.com.", Rrtype: mDNS.TypeCNAME, Class: mDNS.ClassINET},
					Target: "app.example.com.cdn.example.net.",
				},
				// AliasMode Priority=0 must be ignored.
				&mDNS.HTTPS{
					SVCB: mDNS.SVCB{
						Hdr:      mDNS.RR_Header{Name: "app.example.com.cdn.example.net.", Rrtype: mDNS.TypeHTTPS, Class: mDNS.ClassINET},
						Priority: 0,
						Value:    []mDNS.SVCBKeyValue{&mDNS.SVCBECHConfig{ECH: []byte("alias-bad")}},
					},
				},
				&mDNS.HTTPS{
					SVCB: mDNS.SVCB{
						Hdr:      mDNS.RR_Header{Name: "app.example.com.cdn.example.net.", Rrtype: mDNS.TypeHTTPS, Class: mDNS.ClassINET},
						Priority: 1,
						Value:    []mDNS.SVCBKeyValue{&mDNS.SVCBECHConfig{ECH: goodECH}},
					},
				},
			}
			return resp
		},
	}
	echCNAME := ech.NewECHClientConfig("app.example.com", &tls.Config{MinVersion: tls.VersionTLS12}, cnameTransport)
	if _, err := echCNAME.Client(context.Background(), c1); err != nil {
		t.Fatalf("ECH CNAME Client failed: %v", err)
	}
	if string(echCNAME.Config.EncryptedClientHelloConfigList) != string(goodECH) {
		t.Fatalf("expected CNAME ECH %q, got %q", goodECH, echCNAME.Config.EncryptedClientHelloConfigList)
	}

	// Mismatched response ID must not populate ECH config.
	badIDTransport := &fakeECHDNSTransport{
		respFn: func(req *mDNS.Msg) *mDNS.Msg {
			resp := new(mDNS.Msg).SetReply(req)
			resp.Id = req.Id ^ 0x1234
			resp.Answer = []mDNS.RR{
				&mDNS.HTTPS{
					SVCB: mDNS.SVCB{
						Hdr:      mDNS.RR_Header{Name: "spoof.example.", Rrtype: mDNS.TypeHTTPS, Class: mDNS.ClassINET},
						Priority: 1,
						Value:    []mDNS.SVCBKeyValue{&mDNS.SVCBECHConfig{ECH: []byte("spoofed")}},
					},
				},
			}
			return resp
		},
	}
	echBadID := ech.NewECHClientConfig("spoof.example", &tls.Config{MinVersion: tls.VersionTLS12}, badIDTransport)
	if _, err := echBadID.Client(context.Background(), c1); err != nil {
		t.Fatalf("ECH bad-ID fallback Client failed: %v", err)
	}
	if len(echBadID.Config.EncryptedClientHelloConfigList) != 0 {
		t.Fatalf("accepted ECH config from mismatched DNS TXID: %x", echBadID.Config.EncryptedClientHelloConfigList)
	}
}

