package libcore

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"sync/atomic"
	"testing"
)

type roundTripFunc func(*http.Request) (*http.Response, error)

func (f roundTripFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

func redirectResponse(req *http.Request, loc string) *http.Response {
	h := make(http.Header)
	h.Set("Location", loc)
	return &http.Response{
		StatusCode: http.StatusFound,
		Header:     h,
		Body:       http.NoBody,
		Request:    req,
	}
}

func TestRedirectPolicyKeepsGuardAcrossMultiHopBounce(t *testing.T) {
	var hop2Guard atomic.Bool
	var hop2Hit atomic.Bool
	var sameOriginGuard atomic.Bool

	client := &http.Client{
		CheckRedirect: validateRedirectPolicy,
		Transport: roundTripFunc(func(req *http.Request) (*http.Response, error) {
			guarded := requiresPublicDialAddr(req.Context())
			switch req.URL.String() {
			case "http://a.example/start":
				return redirectResponse(req, "http://b.example/hop"), nil
			case "http://b.example/hop":
				if !guarded {
					t.Errorf("hop 1 (b.example) must carry cross-origin guard")
				}
				return redirectResponse(req, "http://a.example/rebound"), nil
			case "http://a.example/rebound":
				hop2Hit.Store(true)
				hop2Guard.Store(guarded)
				return &http.Response{StatusCode: http.StatusOK, Header: make(http.Header), Body: http.NoBody, Request: req}, nil
			case "http://same.example/one":
				return redirectResponse(req, "http://same.example/two"), nil
			case "http://same.example/two":
				sameOriginGuard.Store(guarded)
				return &http.Response{StatusCode: http.StatusOK, Header: make(http.Header), Body: http.NoBody, Request: req}, nil
			default:
				return nil, fmt.Errorf("unexpected URL %s", req.URL)
			}
		}),
	}

	resp, err := client.Get("http://a.example/start")
	if err != nil {
		t.Fatalf("bounce chain failed: %v", err)
	}
	_ = resp.Body.Close()
	if !hop2Hit.Load() || !hop2Guard.Load() {
		t.Fatalf("A -> B -> A must retain cross-origin guard on hop 2 (hit=%v guarded=%v)", hop2Hit.Load(), hop2Guard.Load())
	}

	resp2, err := client.Get("http://same.example/one")
	if err != nil {
		t.Fatalf("same-origin chain failed: %v", err)
	}
	_ = resp2.Body.Close()
	if sameOriginGuard.Load() {
		t.Fatalf("pure same-origin redirect must not force public-IP guard")
	}
}

func TestTrySocks5NeverDowngradesToDirectMidRedirect(t *testing.T) {
	var osDNSCalls atomic.Int32
	prevLookup := lookupIPAddrFunc
	lookupIPAddrFunc = func(ctx context.Context, host string) ([]net.IPAddr, error) {
		osDNSCalls.Add(1)
		return []net.IPAddr{{IP: net.ParseIP("93.184.216.34")}}, nil
	}
	t.Cleanup(func() { lookupIPAddrFunc = prevLookup })

	// Start a minimal mock SOCKS5 listener that only allows the first connection,
	// then closes the listener to simulate VPN teardown before hop 2.
	socksLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	socksPort := int32(socksLn.Addr().(*net.TCPAddr).Port)

	targetLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer targetLn.Close()
	go func() {
		c, acceptErr := targetLn.Accept()
		if acceptErr == nil {
			_ = c.Close()
		}
	}()

	go func() {
		c, acceptErr := socksLn.Accept()
		if acceptErr != nil {
			return
		}
		// Immediately stop listening after accepting hop 0.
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
		_, _ = c.Write([]byte{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 80})
	}()

	client := NewHttpClient().(*httpClient)
	client.TrySocks5(socksPort)
	defer client.Close()

	baseCtx, used := withSocks5SessionTracker(context.Background())

	// Hop 0 connects through SOCKS5 -> marks session pinned to proxy.
	conn, dialErr := client.h1h2Transport.DialContext(baseCtx, "tcp", "initial.example:80")
	if dialErr != nil {
		t.Fatalf("hop 0 over SOCKS5 failed: %v", dialErr)
	}
	_ = conn.Close()
	if !used.Load() {
		t.Fatal("expected hop 0 SOCKS5 dial to pin session tracker")
	}

	// Hop 1 cross-origin redirect after SOCKS5 listener closed -> must fail closed with 0 OS DNS calls.
	hop1Ctx := withCrossOriginRedirectGuard(baseCtx)
	if c2, err := client.h1h2Transport.DialContext(hop1Ctx, "tcp", "redirected.example:443"); err == nil {
		_ = c2.Close()
		t.Fatal("hop 1 unexpectedly fell back to direct after SOCKS5 dropped")
	}
	if calls := osDNSCalls.Load(); calls != 0 {
		t.Fatalf("mid-redirect TrySocks5 drop leaked %d OS DNS lookup(s)", calls)
	}
}

func TestIPv6TransitionPrefixesBlockedInRedirectAndProbeChecks(t *testing.T) {
	forbidden := []string{
		"64:ff9b::7f00:1",
		"64:ff9b::a00:1",
		"64:ff9b::c612:1",
		"64:ff9b:1::a9fe:a9fe",
		"2002:7f00:1::1",
		"::7f00:1",
		"fec0::1",
		"100::1",
		"2001:db8::1",
	}
	for _, raw := range forbidden {
		addr := netip.MustParseAddr(raw)
		if !isForbiddenRedirectAddr(addr) {
			t.Errorf("isForbiddenRedirectAddr(%s) = false, want true", raw)
		}
	}
	if isUsableLiteralAddr(netip.MustParseAddr("64:ff9b::7f00:1")) {
		t.Error("isUsableLiteralAddr accepted NAT64 loopback 64:ff9b::7f00:1")
	}
	if isUsableLiteralAddr(netip.MustParseAddr("64:ff9b::c612:1")) {
		t.Error("isUsableLiteralAddr accepted NAT64 FakeIP 64:ff9b::c612:1")
	}
	if !isUsableLiteralAddr(netip.MustParseAddr("fd7a:115c:a1e0::1")) {
		t.Error("isUsableLiteralAddr must keep allowing explicit Tailscale ULA literal")
	}
}

func TestFetchOptionalGeoSHA256UsesTypedHTTPStatus(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/missing.db.sha256sum":
			w.WriteHeader(http.StatusNotFound)
			_, _ = w.Write([]byte("not found"))
		case "/spoofed500.db.sha256sum":
			w.WriteHeader(http.StatusInternalServerError)
			_, _ = w.Write([]byte("upstream returned HTTP 404 in body"))
		default:
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef  geo.db\n"))
		}
	}))
	defer srv.Close()

	client := NewHttpClient()
	defer client.Close()

	if sum, has, err := fetchOptionalGeoSHA256(client, srv.URL+"/missing.db"); err != nil || has || sum != nil {
		t.Fatalf("404 sidecar = (%x, %v, %v), want (nil, false, nil)", sum, has, err)
	}
	if _, has, err := fetchOptionalGeoSHA256(client, srv.URL+"/spoofed500.db"); err == nil || !has {
		t.Fatalf("500 with 'HTTP 404' body must fail closed, got has=%v err=%v", has, err)
	} else {
		var statusErr *httpStatusError
		if !errors.As(err, &statusErr) || statusErr.StatusCode != http.StatusInternalServerError {
			t.Fatalf("expected wrapped *httpStatusError(500), got %v", err)
		}
	}
	if sum, has, err := fetchOptionalGeoSHA256(client, srv.URL+"/valid.db"); err != nil || !has || len(sum) != 32 {
		t.Fatalf("valid sidecar = (%x, %v, %v), want 32-byte digest", sum, has, err)
	}
}
