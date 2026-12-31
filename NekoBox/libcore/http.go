package libcore

import (
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/tls"
	"crypto/x509"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"libcore/device"
	"libcore/ech"
	"libcore/netsafe"
	"log"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/quic-go"
	"github.com/sagernet/quic-go/http3"
	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/common/varbin"
	"github.com/sagernet/sing/protocol/socks/socks5"
)

var (
	errFailConnectSocks5 = errors.New("fail connect socks5")
	errUnsafeRedirect    = errors.New("http redirect blocked by security policy")
	errBodyReadTimeout   = errors.New("http response body read timed out")
)

type httpStatusError struct {
	StatusCode int
	Message    string
}

func (e *httpStatusError) Error() string {
	return e.Message
}

const (
	// DefaultHTTPResponseMaxSize is the hard cap used by the legacy gomobile
	// methods. Callers that need a different budget can use the *WithLimit
	// methods without changing the existing API.
	DefaultHTTPResponseMaxSize int64 = 64 << 20

	// maxErrorBodyBytes limits how much of a non-200 response body is read
	// solely to build a diagnostic error snippet.
	maxErrorBodyBytes int64 = 4 << 10

	// errorSnippetReadTimeout caps error response body reads so a slow non-200
	// endpoint cannot stall error reporting.
	errorSnippetReadTimeout = 5 * time.Second

	// maxRedirectHops matches Go's standard limit while enforcing security checks.
	maxRedirectHops = 10

	// defaultBodyReadTimeout bounds in-memory response body reads against
	// slow-drip tarpit servers after response headers arrive.
	defaultBodyReadTimeout = 30 * time.Second

	// defaultStreamReadTimeout bounds streaming file downloads (e.g. GeoIP/GeoSite)
	// so broken connections cannot stall indefinitely.
	defaultStreamReadTimeout = 10 * time.Minute
)

// validateRedirectPolicy enforces HTTP redirect safety for libcore clients.
//
// Parameters:
//   - req: The candidate redirected *http.Request.
//   - via: Previously executed requests in the redirect chain (oldest first).
//
// Returns nil when the redirect is permitted, or an error wrapping
// errUnsafeRedirect (or the hop-limit error) when blocked.
//
// Policy:
//  1. Caps redirects at maxRedirectHops.
//  2. Allows only http/https schemes.
//  3. Blocks HTTPS-to-HTTP protocol downgrades.
//  4. Blocks redirects to loopback, private, link-local, CGNAT, FakeIP, or
//     reserved hosts unless the redirect remains on the exact initial Host
//     explicitly requested by the caller (e.g. self-hosted LAN subscriptions).
func validateRedirectPolicy(req *http.Request, via []*http.Request) error {
	if len(via) >= maxRedirectHops {
		return errors.New("stopped after 10 redirects")
	}
	if req == nil || req.URL == nil {
		return errUnsafeRedirect
	}
	scheme := strings.ToLower(req.URL.Scheme)
	if scheme != "http" && scheme != "https" {
		return fmt.Errorf("%w: unsupported scheme %q", errUnsafeRedirect, scheme)
	}
	if len(via) > 0 && via[len(via)-1].URL != nil {
		// Prevent TLS downgrade from HTTPS to cleartext HTTP (protects credentials
		// and prevents silent MITM downgrade on subscriptions and downloads).
		if strings.EqualFold(via[len(via)-1].URL.Scheme, "https") && scheme == "http" {
			return fmt.Errorf("%w: https to http downgrade", errUnsafeRedirect)
		}
	}
	targetHost := strings.ToLower(strings.TrimSuffix(req.URL.Hostname(), "."))
	// Keep the cross-origin guard active for every hop once any prior hop left
	// the initial origin (scheme + normalized host + effective port), so
	// http://127.0.0.1 -> https://127.0.0.1 is treated as cross-origin while
	// https://192.168.1.10:443 -> https://192.168.1.10 remains same-origin.
	stayedOnInitialAuthority := len(via) > 0 && sameNormalizedOrigin(via[0].URL, req.URL)
	if stayedOnInitialAuthority {
		for _, prev := range via[1:] {
			if !sameNormalizedOrigin(via[0].URL, prev.URL) {
				stayedOnInitialAuthority = false
				break
			}
		}
	}
	if isForbiddenRedirectHost(targetHost) {
		if !stayedOnInitialAuthority {
			return fmt.Errorf("%w: private or local redirect target", errUnsafeRedirect)
		}
	}
	if !stayedOnInitialAuthority {
		if (req.Body != nil && req.Body != http.NoBody) || req.ContentLength > 0 {
			return fmt.Errorf("%w: refusing to replay request body across origins", errUnsafeRedirect)
		}
		stripCrossOriginRedirectHeaders(req.Header)
		*req = *req.WithContext(withCrossOriginRedirectGuard(req.Context()))
	}
	return nil
}

func normalizedOrigin(u *url.URL) (scheme, host, port string, ok bool) {
	if u == nil || u.Host == "" {
		return "", "", "", false
	}
	scheme = strings.ToLower(strings.TrimSpace(u.Scheme))
	host = strings.ToLower(strings.TrimSuffix(u.Hostname(), "."))
	if scheme == "" || host == "" {
		return "", "", "", false
	}
	port = u.Port()
	if port == "" {
		switch scheme {
		case "http":
			port = "80"
		case "https":
			port = "443"
		}
	}
	return scheme, host, port, true
}

func sameNormalizedOrigin(a, b *url.URL) bool {
	s1, h1, p1, ok1 := normalizedOrigin(a)
	s2, h2, p2, ok2 := normalizedOrigin(b)
	return ok1 && ok2 && s1 == s2 && h1 == h2 && p1 == p2
}

var safeCrossOriginRedirectHeaders = map[string]struct{}{
	"Accept":            {},
	"Accept-Encoding":   {},
	"Accept-Language":   {},
	"Cache-Control":     {},
	"If-Modified-Since": {},
	"If-None-Match":     {},
	"Pragma":            {},
	"Range":             {},
	"User-Agent":        {},
}

// stripCrossOriginRedirectHeaders removes Referer (which carries full path/query
// tokens on same-scheme cross-origin redirects), Authorization, Cookie, and any
// custom credential headers whenever a redirect leaves the initial authority.
func stripCrossOriginRedirectHeaders(h http.Header) {
	if h == nil {
		return
	}
	for k := range h {
		if _, allowed := safeCrossOriginRedirectHeaders[http.CanonicalHeaderKey(k)]; !allowed {
			delete(h, k)
		}
	}
}

type crossOriginRedirectGuardKey struct{}
type socks5SessionUsedKey struct{}

func withCrossOriginRedirectGuard(ctx context.Context) context.Context {
	if ctx == nil {
		ctx = context.Background()
	}
	return context.WithValue(ctx, crossOriginRedirectGuardKey{}, true)
}

func requiresPublicDialAddr(ctx context.Context) bool {
	if ctx == nil {
		return false
	}
	v, _ := ctx.Value(crossOriginRedirectGuardKey{}).(bool)
	return v
}

func withSocks5SessionTracker(ctx context.Context) (context.Context, *atomic.Bool) {
	if ctx == nil {
		ctx = context.Background()
	}
	used := &atomic.Bool{}
	return context.WithValue(ctx, socks5SessionUsedKey{}, used), used
}

func socks5SessionTracker(ctx context.Context) *atomic.Bool {
	if ctx == nil {
		return nil
	}
	used, _ := ctx.Value(socks5SessionUsedKey{}).(*atomic.Bool)
	return used
}

var lookupIPAddrFunc = func(ctx context.Context, host string) ([]net.IPAddr, error) {
	return net.DefaultResolver.LookupIPAddr(ctx, host)
}

// isForbiddenRedirectHost checks whether a redirect target host is a local
// hostname or non-public IP literal (loopback, RFC1918, link-local, CGNAT,
// FakeIP 198.18.0.0/15, IPv6 ULA/NAT64-private/6to4-private, unspecified, multicast, or reserved).
func isForbiddenRedirectHost(host string) bool {
	if host == "" || strings.Contains(host, "%") || host == "localhost" || strings.HasSuffix(host, ".localhost") || strings.HasSuffix(host, ".local") {
		return true
	}
	addr, err := netip.ParseAddr(host)
	if err != nil {
		return false
	}
	return isForbiddenRedirectAddr(addr)
}

func isForbiddenRedirectAddr(addr netip.Addr) bool {
	return !netsafe.IsPublicUnicast(addr)
}

func resolvePublicDialAddresses(ctx context.Context, addr string) ([]string, error) {
	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		return nil, err
	}
	cleanHost := strings.ToLower(strings.TrimSuffix(strings.Trim(host, "[]"), "."))
	if isForbiddenRedirectHost(cleanHost) {
		return nil, fmt.Errorf("%w: private or local target host %q", errUnsafeRedirect, host)
	}
	if ip, parseErr := netip.ParseAddr(cleanHost); parseErr == nil {
		if isForbiddenRedirectAddr(ip) {
			return nil, fmt.Errorf("%w: non-public target IP %s", errUnsafeRedirect, ip)
		}
		return []string{net.JoinHostPort(ip.Unmap().String(), port)}, nil
	}
	if lookupIPAddrFunc == nil {
		return nil, fmt.Errorf("%w: no resolver available for %q", errUnsafeRedirect, host)
	}
	ipAddrs, err := lookupIPAddrFunc(ctx, cleanHost)
	if err != nil {
		return nil, err
	}
	if len(ipAddrs) == 0 {
		return nil, &net.DNSError{Err: "no such host", Name: cleanHost, IsNotFound: true}
	}
	targets := make([]string, 0, len(ipAddrs))
	for _, ipAddr := range ipAddrs {
		parsed, ok := netip.AddrFromSlice(ipAddr.IP)
		if !ok {
			return nil, fmt.Errorf("%w: invalid resolved IP for %q", errUnsafeRedirect, host)
		}
		parsed = parsed.Unmap()
		if isForbiddenRedirectAddr(parsed) {
			return nil, fmt.Errorf("%w: host %q resolved to non-public IP %s", errUnsafeRedirect, host, parsed)
		}
		targets = append(targets, net.JoinHostPort(parsed.String(), port))
	}
	return targets, nil
}

func dialDirectGuarded(ctx context.Context, dialer *net.Dialer, network, addr string) (net.Conn, error) {
	if !requiresPublicDialAddr(ctx) {
		return dialer.DialContext(ctx, network, addr)
	}
	targets, err := resolvePublicDialAddresses(ctx, addr)
	if err != nil {
		return nil, err
	}
	var lastErr error
	for _, target := range targets {
		conn, dialErr := dialer.DialContext(ctx, network, target)
		if dialErr == nil {
			return conn, nil
		}
		lastErr = dialErr
	}
	return nil, lastErr
}

// h1TransportCloser adapts *http.Transport (which only has
// CloseIdleConnections) to io.Closer for unified transport cleanup.
type h1TransportCloser struct {
	*http.Transport
}

func (c h1TransportCloser) Close() error {
	c.Transport.CloseIdleConnections()
	return nil
}

var ErrHTTPResponseTooLarge = errors.New("http response body exceeds maximum size")

type HTTPClient interface {
	RestrictedTLS()
	ModernTLS()
	PinnedTLS12()
	PinnedSHA256(sumHex string)
	TrySocks5(port int32)
	ForceSocks5(port int32)
	TryH3Direct()
	KeepAlive()
	NewRequest() HTTPRequest
	Close()
}

type HTTPRequest interface {
	SetURL(link string) error
	SetMethod(method string)
	SetHeader(key string, value string)
	SetContent(content []byte)
	SetContentString(content string)
	SetUserAgent(userAgent string)
	AllowInsecure()
	Execute() (HTTPResponse, error)
}

type HTTPResponse interface {
	GetFinalURL() *StringBox
	GetHeader(string) *StringBox
	GetContent() ([]byte, error)
	GetContentWithLimit(maxBytes int64) ([]byte, error)
	GetContentString() (*StringBox, error)
	WriteTo(path string) error
	WriteToWithLimit(path string, maxBytes int64) error
	Close()
}

var (
	_ HTTPClient   = (*httpClient)(nil)
	_ HTTPRequest  = (*httpRequest)(nil)
	_ HTTPResponse = (*httpResponse)(nil)
)

type httpClient struct {
	mu                  sync.Mutex
	tls                 tls.Config
	h1h2Used            bool
	h1h2CAGen           uint64
	tlsChangedAfterUse  bool
	transportDirty      bool
	dialContextOverride func(ctx context.Context, network, addr string) (net.Conn, error)
	keepAliveOverride   bool
	h1h2Transport       http.Transport
	h1h2Client          http.Client
	trySocks5           bool
	forceSocks5         bool
	tryH3Direct         bool
	timeout             time.Duration
}

func NewHttpClient() HTTPClient {
	syncRootCACertsFromDisk()
	client := new(httpClient)
	client.h1h2Client.Transport = &client.h1h2Transport
	client.h1h2Client.CheckRedirect = validateRedirectPolicy
	client.h1h2Transport.ForceAttemptHTTP2 = true
	baseDialer := &net.Dialer{Timeout: 10 * time.Second}
	client.h1h2Transport.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
		return dialDirectGuarded(ctx, baseDialer, network, addr)
	}
	client.h1h2Transport.TLSHandshakeTimeout = 10 * time.Second
	client.h1h2Transport.ResponseHeaderTimeout = 10 * time.Second
	// Note: DisableKeepAlives is true by default (short-lived requests, no idle sockets).
	// IdleConnTimeout is only meaningful when KeepAlive() is called.
	client.h1h2Transport.DisableKeepAlives = true
	client.timeout = 10 * time.Second
	return client
}

func (c *httpClient) ModernTLS() {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.tls.MinVersion = tls.VersionTLS12
	if c.h1h2Used {
		c.tlsChangedAfterUse = true
	}
	// c.tls.CipherSuites = nekoutils.Map(tls.CipherSuites(), func(it *tls.CipherSuite) uint16 { return it.ID })
}

func (c *httpClient) RestrictedTLS() {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.tls.MinVersion = tls.VersionTLS13
	if c.h1h2Used {
		c.tlsChangedAfterUse = true
	}
	// c.tls.CipherSuites = nekoutils.Map(nekoutils.Filter(tls.CipherSuites(), func(it *tls.CipherSuite) bool {
	// 	return nekoutils.Contains(it.SupportedVersions, uint16(tls.VersionTLS13))
	// }), func(it *tls.CipherSuite) uint16 {
	// 	return it.ID
	// })
}

func (c *httpClient) PinnedTLS12() {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.tls.MinVersion = tls.VersionTLS12
	c.tls.MaxVersion = tls.VersionTLS12
	if c.h1h2Used {
		c.tlsChangedAfterUse = true
	}
}

func (c *httpClient) PinnedSHA256(sumHex string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	cleanHex := strings.ReplaceAll(strings.TrimSpace(sumHex), ":", "")
	expectedSum, decodeErr := hex.DecodeString(cleanHex)
	c.tls.VerifyPeerCertificate = func(rawCerts [][]byte, verifiedChains [][]*x509.Certificate) error {
		if decodeErr != nil || len(expectedSum) != sha256.Size {
			return errors.New("invalid pinned sha256 sum")
		}
		var leafRaw []byte
		if len(verifiedChains) > 0 && len(verifiedChains[0]) > 0 && verifiedChains[0][0] != nil {
			leafRaw = verifiedChains[0][0].Raw
		} else if len(rawCerts) > 0 {
			leafRaw = rawCerts[0]
		}
		if len(leafRaw) == 0 {
			return errors.New("missing peer leaf certificate")
		}
		certSum := sha256.Sum256(leafRaw)
		if subtle.ConstantTimeCompare(certSum[:], expectedSum) == 1 {
			return nil
		}
		return errors.New("pinned sha256 sum mismatch")
	}
	if c.h1h2Used {
		c.tlsChangedAfterUse = true
	}
}

func dialSocks5Target(ctx context.Context, dialer *net.Dialer, socksAddr string, target string) (net.Conn, error) {
	socksConn, err := dialer.DialContext(ctx, "tcp", socksAddr)
	if err != nil {
		// Caller cancellation/timeout must not be misreported as a dead local SOCKS5 listener.
		if ctxErr := ctx.Err(); ctxErr != nil {
			return nil, ctxErr
		}
		return nil, fmt.Errorf("%w: %w", errFailConnectSocks5, err)
	}
	deadline := time.Now().Add(10 * time.Second)
	if ctxDeadline, ok := ctx.Deadline(); ok && ctxDeadline.Before(deadline) {
		deadline = ctxDeadline
	}
	_ = socksConn.SetDeadline(deadline)
	// Abort promptly if ctx is cancelled without waiting for the socket deadline.
	stopCancel := context.AfterFunc(ctx, func() { _ = socksConn.Close() })
	defer stopCancel()
	reader := varbin.StubReader(socksConn)

	// Phase 1: verify the local 127.0.0.1 SOCKS5 listener itself is alive and completes
	// the no-auth SOCKS5 greeting before sending any remote target address.
	isTimeoutErr := func(e error) bool {
		var ne net.Error
		return errors.Is(e, os.ErrDeadlineExceeded) || (errors.As(e, &ne) && ne.Timeout())
	}
	if err = socks5.WriteAuthRequest(socksConn, socks5.AuthRequest{
		Methods: []byte{socks5.AuthTypeNotRequired},
	}); err != nil {
		_ = socksConn.Close()
		if ctxErr := ctx.Err(); ctxErr != nil {
			return nil, ctxErr
		}
		if isTimeoutErr(err) {
			return nil, err
		}
		return nil, fmt.Errorf("%w: %w", errFailConnectSocks5, err)
	}
	authResp, err := socks5.ReadAuthResponse(reader)
	if err != nil {
		_ = socksConn.Close()
		if ctxErr := ctx.Err(); ctxErr != nil {
			return nil, ctxErr
		}
		if isTimeoutErr(err) {
			return nil, err
		}
		return nil, fmt.Errorf("%w: %w", errFailConnectSocks5, err)
	}
	if authResp.Method != socks5.AuthTypeNotRequired {
		_ = socksConn.Close()
		return nil, fmt.Errorf("%w: socks5 unsupported auth method %d", errFailConnectSocks5, authResp.Method)
	}

	// Phase 2: local SOCKS5 listener is confirmed active; failures from CONNECT
	// reflect the remote target through the proxy, NOT a dead local listener.
	if err = socks5.WriteRequest(socksConn, socks5.Request{
		Command:     socks5.CommandConnect,
		Destination: metadata.ParseSocksaddr(target),
	}); err != nil {
		_ = socksConn.Close()
		return nil, err
	}
	resp, err := socks5.ReadResponse(reader)
	_ = socksConn.SetDeadline(time.Time{})
	if err != nil {
		_ = socksConn.Close()
		return nil, err
	}
	if resp.ReplyCode != socks5.ReplyCodeSuccess {
		_ = socksConn.Close()
		return nil, fmt.Errorf("socks5: request rejected, code=%d", resp.ReplyCode)
	}
	return &socks5TrackedConn{Conn: socksConn}, nil
}

// socks5TrackedConn marks a net.Conn dialed through the local SOCKS5 proxy so
// httptrace.ClientTrace.GotConn can recognize pooled KeepAlive connections
// reused on subsequent requests without invoking DialContext.
type socks5TrackedConn struct {
	net.Conn
}

func (c *socks5TrackedConn) NetConn() net.Conn {
	return c.Conn
}

func isSocks5TrackedConn(conn net.Conn) bool {
	for i := 0; i < 8 && conn != nil; i++ {
		if _, ok := conn.(*socks5TrackedConn); ok {
			return true
		}
		if wrapper, ok := conn.(interface{ NetConn() net.Conn }); ok {
			conn = wrapper.NetConn()
			continue
		}
		if wrapper, ok := conn.(interface{ Unwrap() net.Conn }); ok {
			conn = wrapper.Unwrap()
			continue
		}
		return false
	}
	return false
}

func validateSocks5RedirectTarget(addr string) error {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		return err
	}
	cleanHost := strings.ToLower(strings.TrimSuffix(strings.Trim(host, "[]"), "."))
	if isForbiddenRedirectHost(cleanHost) {
		return fmt.Errorf("%w: private or local target host %q", errUnsafeRedirect, host)
	}
	if ip, parseErr := netip.ParseAddr(cleanHost); parseErr == nil {
		if isForbiddenRedirectAddr(ip) {
			return fmt.Errorf("%w: non-public target IP %s", errUnsafeRedirect, ip)
		}
	}
	return nil
}

var socks5RedirectDNSServers = []string{"1.1.1.1:53", "8.8.8.8:53"}

func queryDNSMessageOverConn(conn net.Conn, domain string, qtype uint16) ([]netip.Addr, error) {
	msg := new(mDNS.Msg)
	msg.SetQuestion(mDNS.Fqdn(domain), qtype)
	msg.RecursionDesired = true
	raw, err := msg.Pack()
	if err != nil {
		return nil, err
	}
	if len(raw) > 65535 {
		return nil, errors.New("DNS query too large")
	}
	var frame bytes.Buffer
	frame.Grow(2 + len(raw))
	_ = binary.Write(&frame, binary.BigEndian, uint16(len(raw)))
	frame.Write(raw)
	if _, err := conn.Write(frame.Bytes()); err != nil {
		return nil, err
	}
	var respLen uint16
	if err := binary.Read(conn, binary.BigEndian, &respLen); err != nil {
		return nil, err
	}
	if respLen == 0 {
		return nil, errors.New("empty DNS response")
	}
	respRaw := make([]byte, respLen)
	if _, err := io.ReadFull(conn, respRaw); err != nil {
		return nil, err
	}
	var resp mDNS.Msg
	if err := resp.Unpack(respRaw); err != nil {
		return nil, err
	}
	if resp.Rcode != mDNS.RcodeSuccess && resp.Rcode != mDNS.RcodeNameError {
		return nil, fmt.Errorf("DNS rcode %d", resp.Rcode)
	}
	var addrs []netip.Addr
	for _, rr := range resp.Answer {
		switch r := rr.(type) {
		case *mDNS.A:
			if ip, ok := netip.AddrFromSlice(r.A); ok {
				addrs = append(addrs, ip.Unmap())
			}
		case *mDNS.AAAA:
			if ip, ok := netip.AddrFromSlice(r.AAAA); ok {
				addrs = append(addrs, ip.Unmap())
			}
		}
	}
	return addrs, nil
}

func queryDNSOverSocks5(ctx context.Context, dialer *net.Dialer, socksAddr string, host string) ([]netip.Addr, error) {
	servers := socks5RedirectDNSServers
	if len(servers) == 0 {
		return nil, fmt.Errorf("%w: no proxy DNS server configured", errUnsafeRedirect)
	}
	var lastErr error
	for index, dnsServer := range servers {
		if ctxErr := ctx.Err(); ctxErr != nil {
			lastErr = ctxErr
			break
		}
		// Give each server its own bounded share of the remaining budget so a blackholed
		// 1.1.1.1 cannot starve the backup 8.8.8.8 server.
		remainingMembers := len(servers) - index
		attemptBudget := 2 * time.Second
		if deadline, ok := ctx.Deadline(); ok {
			remaining := time.Until(deadline)
			if remaining <= 0 {
				lastErr = context.DeadlineExceeded
				break
			}
			if share := remaining / time.Duration(remainingMembers); share < attemptBudget {
				attemptBudget = share
			}
		}
		attemptCtx, cancelAttempt := context.WithTimeout(ctx, attemptBudget)
		conn, dialErr := dialSocks5Target(attemptCtx, dialer, socksAddr, dnsServer)
		if dialErr != nil {
			cancelAttempt()
			// Only abort immediately if the local SOCKS5 listener itself could not be
			// reached on a still-valid parent context. Remote/proxy failures fall through.
			if errors.Is(dialErr, errFailConnectSocks5) && ctx.Err() == nil {
				return nil, dialErr
			}
			lastErr = dialErr
			continue
		}
		_ = conn.SetDeadline(time.Now().Add(attemptBudget))
		addrs4, err4 := queryDNSMessageOverConn(conn, host, mDNS.TypeA)
		_ = conn.Close()
		var addrs []netip.Addr
		addrs = append(addrs, addrs4...)
		if err4 == nil {
			// Also check AAAA so IPv6-only or dual-stack rebinding to ::1/fc00:: is caught.
			if conn6, dial6Err := dialSocks5Target(attemptCtx, dialer, socksAddr, dnsServer); dial6Err == nil {
				_ = conn6.SetDeadline(time.Now().Add(attemptBudget))
				if addrs6, err6 := queryDNSMessageOverConn(conn6, host, mDNS.TypeAAAA); err6 == nil {
					addrs = append(addrs, addrs6...)
				}
				_ = conn6.Close()
			}
			cancelAttempt()
			if len(addrs) > 0 {
				return addrs, nil
			}
			lastErr = fmt.Errorf("no DNS records for %q", host)
			continue
		}
		cancelAttempt()
		lastErr = err4
	}
	if lastErr == nil {
		lastErr = errors.New("DNS lookup failed")
	}
	return nil, fmt.Errorf("%w: failed to validate redirected host %q via proxy DNS: %v", errUnsafeRedirect, host, lastErr)
}

func validateResolvedRedirectIPs(host string, port string, addrs []netip.Addr) ([]string, error) {
	if len(addrs) == 0 {
		return nil, fmt.Errorf("%w: redirected host %q resolved to no addresses", errUnsafeRedirect, host)
	}
	targets := make([]string, 0, len(addrs))
	for _, ip := range addrs {
		if isForbiddenRedirectAddr(ip) {
			return nil, fmt.Errorf("%w: redirected host %q resolved to non-public IP %s", errUnsafeRedirect, host, ip)
		}
		targets = append(targets, net.JoinHostPort(ip.Unmap().String(), port))
	}
	return targets, nil
}

// resolveSocks5RedirectTarget validates cross-origin redirected targets before dialing
// through local SOCKS5. In :bg it resolves via the active BoxInstance remote DNS router;
// in the UI process (where mainInstance is nil) it resolves via DNS-over-TCP tunneled
// through the local SOCKS5 proxy so there is zero OS DNS leak and zero fail-open bypass.
func resolveSocks5RedirectTarget(ctx context.Context, dialer *net.Dialer, socksAddr string, addr string) ([]string, error) {
	if err := validateSocks5RedirectTarget(addr); err != nil {
		return nil, err
	}
	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		return nil, err
	}
	cleanHost := strings.ToLower(strings.TrimSuffix(strings.Trim(host, "[]"), "."))
	if _, parseErr := netip.ParseAddr(cleanHost); parseErr == nil {
		return []string{addr}, nil
	}
	lookupCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()

	mainInstanceAccess.RLock()
	b := mainInstance
	mainInstanceAccess.RUnlock()
	if b != nil {
		if _, instCtx, release, acquireErr := b.acquireActiveBox(); acquireErr == nil {
			defer release()
			if b.dnsRouter != nil && b.dnsTransportManager != nil {
				if instCtx != nil {
					stop := context.AfterFunc(instCtx, cancel)
					defer stop()
				}
				var queryOpts adapter.DNSQueryOptions
				if tr, loaded := b.dnsTransportManager.Transport("dns-remote"); loaded && tr != nil && tr.Type() != C.DNSTypeFakeIP {
					queryOpts.Transport = tr
				} else if def := b.dnsTransportManager.Default(); def != nil &&
					def.Type() != C.DNSTypeFakeIP &&
					def.Type() != C.DNSTypeLocal &&
					def.Tag() != "dns-local" &&
					def.Tag() != "dns-direct" {
					queryOpts.Transport = def
				}
				if queryOpts.Transport != nil {
					addrs, lookupErr := b.dnsRouter.Lookup(lookupCtx, cleanHost, queryOpts)
					if lookupErr != nil || len(addrs) == 0 {
						return nil, fmt.Errorf("%w: failed to validate redirected host %q via box remote DNS: %v", errUnsafeRedirect, host, lookupErr)
					}
					return validateResolvedRedirectIPs(host, port, addrs)
				}
			}
		}
	}

	addrs, err := queryDNSOverSocks5(lookupCtx, dialer, socksAddr, cleanHost)
	if err != nil {
		return nil, err
	}
	return validateResolvedRedirectIPs(host, port, addrs)
}

func dialSocks5Targets(ctx context.Context, dialer *net.Dialer, socksAddr string, targets []string) (net.Conn, error) {
	var lastErr error
	for _, target := range targets {
		conn, err := dialSocks5Target(ctx, dialer, socksAddr, target)
		if err == nil {
			return conn, nil
		}
		lastErr = err
		if ctx.Err() != nil {
			break
		}
	}
	return nil, lastErr
}

func (c *httpClient) TrySocks5(port int32) {
	c.mu.Lock()
	defer c.mu.Unlock()
	dialer := &net.Dialer{Timeout: 10 * time.Second}
	socksAddr := "127.0.0.1:" + strconv.Itoa(int(port))
	dialFn := func(ctx context.Context, network, addr string) (net.Conn, error) {
		c.mu.Lock()
		tryH3 := c.tryH3Direct
		c.mu.Unlock()
		guarded := requiresPublicDialAddr(ctx)
		tracker := socks5SessionTracker(ctx)
		pinnedToProxy := tracker != nil && tracker.Load()
		targets := []string{addr}
		socksUnavailable := false
		if guarded {
			resolvedTargets, err := resolveSocks5RedirectTarget(ctx, dialer, socksAddr, addr)
			if err != nil {
				// Never downgrade to direct once an earlier hop of this request already
				// traversed SOCKS5 (the redirect target itself was proxy-discovered).
				if pinnedToProxy {
					return nil, err
				}
				// Only allow the legacy direct fallback when the local SOCKS5 listener is
				// genuinely unreachable (not when our lookup timeout expired or the exit
				// node failed remote DNS), so a live proxy is never bypassed on remote failure.
				if errors.Is(err, errFailConnectSocks5) && ctx.Err() == nil {
					if tryH3 {
						return nil, err
					}
					socksUnavailable = true
				} else {
					return nil, err
				}
			} else {
				targets = resolvedTargets
			}
		}
		if !socksUnavailable {
			if socksConn, err := dialSocks5Targets(ctx, dialer, socksAddr, targets); err == nil {
				if tracker != nil {
					tracker.Store(true)
				}
				return socksConn, nil
			} else {
				if pinnedToProxy || guarded || !errors.Is(err, errFailConnectSocks5) || ctx.Err() != nil {
					return nil, err
				}
				if tryH3 {
					return nil, errFailConnectSocks5
				}
			}
		}
		// Direct fallback is only permitted when no prior hop of this request used SOCKS5,
		// and still enforces OS DNS resolution + public IP validation on cross-origin redirects.
		return dialDirectGuarded(ctx, dialer, network, addr)
	}
	if c.h1h2Used {
		c.dialContextOverride = dialFn
		c.transportDirty = true
	} else {
		c.h1h2Transport.DialContext = dialFn
	}
	c.trySocks5 = true
	c.forceSocks5 = false
}

// ForceSocks5 routes all requests strictly through the local SOCKS5 proxy and
// fails closed without falling back to direct TCP or HTTP/3 connections.
func (c *httpClient) ForceSocks5(port int32) {
	c.mu.Lock()
	defer c.mu.Unlock()
	dialer := &net.Dialer{Timeout: 10 * time.Second}
	socksAddr := "127.0.0.1:" + strconv.Itoa(int(port))
	dialFn := func(ctx context.Context, network, addr string) (net.Conn, error) {
		targets := []string{addr}
		if requiresPublicDialAddr(ctx) {
			resolvedTargets, err := resolveSocks5RedirectTarget(ctx, dialer, socksAddr, addr)
			if err != nil {
				return nil, err
			}
			targets = resolvedTargets
		}
		socksConn, err := dialSocks5Targets(ctx, dialer, socksAddr, targets)
		if err != nil {
			if errors.Is(err, errFailConnectSocks5) {
				return nil, err
			}
			return nil, fmt.Errorf("%w: %v", errFailConnectSocks5, err)
		}
		return socksConn, nil
	}
	if c.h1h2Used {
		c.dialContextOverride = dialFn
		c.transportDirty = true
	} else {
		c.h1h2Transport.DialContext = dialFn
	}
	c.trySocks5 = true
	c.forceSocks5 = true
	c.tryH3Direct = false
}

func (c *httpClient) TryH3Direct() {
	c.mu.Lock()
	defer c.mu.Unlock()
	if !c.forceSocks5 {
		c.tryH3Direct = true
	}
}

func (c *httpClient) KeepAlive() {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.h1h2Used {
		c.keepAliveOverride = true
		c.transportDirty = true
		return
	}
	c.h1h2Transport.ForceAttemptHTTP2 = true
	c.h1h2Transport.DisableKeepAlives = false
	c.h1h2Transport.IdleConnTimeout = 30 * time.Second
}

func (c *httpClient) NewRequest() HTTPRequest {
	req := &httpRequest{httpClient: c}
	req.request = http.Request{
		Method: "GET",
		Header: http.Header{},
	}
	return req
}

func (c *httpClient) Close() {
	c.h1h2Transport.CloseIdleConnections()
}

type httpRequest struct {
	*httpClient
	request       http.Request
	allowInsecure bool
}

func (r *httpRequest) AllowInsecure() {
	r.allowInsecure = true
}

func (r *httpRequest) requestTLSConfig() *tls.Config {
	r.mu.Lock()
	cfg := r.tls.Clone()
	r.mu.Unlock()
	if cfg.RootCAs == nil {
		cfg.RootCAs = currentRootCAs()
	}
	if r.allowInsecure {
		cfg.InsecureSkipVerify = true
	}
	return cfg
}

func (r *httpRequest) prepareH1H2Client() (*http.Client, io.Closer) {
	r.mu.Lock()
	defer r.mu.Unlock()

	customRoots := currentRootCAs()
	caGen := currentCustomCAGen()
	if r.allowInsecure || r.tlsChangedAfterUse || r.transportDirty || (r.h1h2Used && r.h1h2CAGen != caGen) {
		tr := r.h1h2Transport.Clone()
		if r.dialContextOverride != nil {
			tr.DialContext = r.dialContextOverride
		}
		if r.keepAliveOverride {
			tr.ForceAttemptHTTP2 = true
			tr.DisableKeepAlives = false
			tr.IdleConnTimeout = 30 * time.Second
		}
		tr.TLSClientConfig = r.tls.Clone()
		if tr.TLSClientConfig.RootCAs == nil {
			tr.TLSClientConfig.RootCAs = customRoots
		}
		if r.allowInsecure {
			tr.TLSClientConfig.InsecureSkipVerify = true
			tr.DisableKeepAlives = true
		}
		return &http.Client{Transport: tr, CheckRedirect: validateRedirectPolicy}, h1TransportCloser{tr}
	}
	if !r.h1h2Used {
		cfg := r.tls.Clone()
		if cfg.RootCAs == nil {
			cfg.RootCAs = customRoots
		}
		r.h1h2Transport.TLSClientConfig = cfg
		r.h1h2CAGen = caGen
		r.h1h2Used = true
	}
	return &r.h1h2Client, nil
}

func (r *httpRequest) cloneRequest(ctx context.Context) (*http.Request, error) {
	req := r.request.Clone(ctx)
	if r.request.GetBody != nil {
		body, err := r.request.GetBody()
		if err != nil {
			return nil, err
		}
		req.Body = body
	}
	return req, nil
}

func (r *httpRequest) SetURL(link string) (err error) {
	r.request.URL, err = url.Parse(link)
	if err != nil {
		return
	}
	if r.request.URL.User != nil {
		user := r.request.URL.User.Username()
		password, _ := r.request.URL.User.Password()
		r.request.SetBasicAuth(user, password)
	}
	return
}

func (r *httpRequest) SetMethod(method string) {
	r.request.Method = method
}

func (r *httpRequest) SetHeader(key string, value string) {
	r.request.Header.Set(key, value)
}

func (r *httpRequest) SetUserAgent(userAgent string) {
	r.request.Header.Set("User-Agent", userAgent)
}

func (r *httpRequest) SetContent(content []byte) {
	copied := append([]byte(nil), content...)
	r.request.Body = io.NopCloser(bytes.NewReader(copied))
	r.request.GetBody = func() (io.ReadCloser, error) {
		return io.NopCloser(bytes.NewReader(copied)), nil
	}
	r.request.ContentLength = int64(len(copied))
}

func (r *httpRequest) SetContentString(content string) {
	r.SetContent([]byte(content))
}

// doWithHeaderTimeout bounds dial, handshake, and response headers to timeout
// without cancelling the returned response body read after headers arrive.
func doWithHeaderTimeout(
	parent context.Context,
	timeout time.Duration,
	do func(ctx context.Context) (*http.Response, io.Closer, error),
) (*http.Response, io.Closer, context.CancelFunc, error) {
	ctx, cancelCause := context.WithCancelCause(parent)
	var (
		mu          sync.Mutex
		headersDone bool
		timedOut    bool
	)
	var timer *time.Timer
	if timeout > 0 {
		timer = time.AfterFunc(timeout, func() {
			mu.Lock()
			if !headersDone {
				timedOut = true
				cancelCause(context.DeadlineExceeded)
			}
			mu.Unlock()
		})
	}
	defer func() {
		mu.Lock()
		headersDone = true
		mu.Unlock()
		if timer != nil {
			timer.Stop()
		}
	}()

	response, transport, err := do(ctx)
	mu.Lock()
	headersDone = true
	wasTimedOut := timedOut
	mu.Unlock()
	if timer != nil {
		timer.Stop()
	}

	cancel := func() { cancelCause(nil) }
	if err != nil {
		cancel()
		if response != nil && response.Body != nil {
			_ = response.Body.Close()
		}
		if transport != nil {
			_ = transport.Close()
		}
		if wasTimedOut && errors.Is(context.Cause(ctx), context.DeadlineExceeded) {
			return nil, nil, nil, context.DeadlineExceeded
		}
		return nil, nil, nil, err
	}
	if wasTimedOut {
		cancel()
		if response != nil && response.Body != nil {
			_ = response.Body.Close()
		}
		if transport != nil {
			_ = transport.Close()
		}
		return nil, nil, nil, context.DeadlineExceeded
	}
	return response, transport, cancel, nil
}

func (r *httpRequest) Execute() (resp HTTPResponse, err error) {
	defer device.DeferPanicToError("http execute", func(panicErr error) {
		log.Println(panicErr)
		resp = nil
		err = panicErr
	})
	if r.request.URL == nil {
		return nil, errors.New("request URL is not set")
	}
	r.mu.Lock()
	tryH3Direct := r.tryH3Direct
	trySocks5 := r.trySocks5
	forceSocks5 := r.forceSocks5
	r.mu.Unlock()

	// full direct
	if !forceSocks5 && tryH3Direct && !trySocks5 {
		return r.doH3Direct()
	}

	client, transportCloser := r.prepareH1H2Client()
	baseCtx, usedSocks5 := withSocks5SessionTracker(r.request.Context())
	baseCtx = httptrace.WithClientTrace(baseCtx, &httptrace.ClientTrace{
		GotConn: func(info httptrace.GotConnInfo) {
			if isSocks5TrackedConn(info.Conn) {
				usedSocks5.Store(true)
			}
		},
	})
	response, closer, cancel, err := doWithHeaderTimeout(
		baseCtx,
		r.timeout,
		func(ctx context.Context) (*http.Response, io.Closer, error) {
			request, cloneErr := r.cloneRequest(ctx)
			if cloneErr != nil {
				return nil, transportCloser, cloneErr
			}
			res, doErr := client.Do(request)
			return res, transportCloser, doErr
		},
	)
	if err != nil {
		// trySocks5 && tryH3Direct (never bypass when forceSocks5 is set or an earlier hop already used SOCKS5)
		if !forceSocks5 && tryH3Direct && !usedSocks5.Load() && errors.Is(err, errFailConnectSocks5) {
			return r.doH3Direct()
		}
		return nil, err
	}
	httpResp := &httpResponse{
		Response:        response,
		transportCloser: closer,
		cancelFunc:      cancel,
	}
	if response.StatusCode != http.StatusOK {
		errMsg := httpResp.errorString()
		httpResp.closeResources()
		return nil, &httpStatusError{StatusCode: response.StatusCode, Message: errMsg}
	}
	return httpResp, nil
}

type requestFunc func(ctx context.Context) (response *http.Response, transport io.Closer, err error)

func (r *httpRequest) doH3Direct() (HTTPResponse, error) {
	if r.request.URL == nil {
		return nil, errors.New("request URL is not set")
	}
	tlsCfg := r.requestTLSConfig()
	handshakeTimeout := r.timeout
	if handshakeTimeout <= 0 {
		handshakeTimeout = 10 * time.Second
	}

	funcs := []requestFunc{
		// Http(s) With Ech
		func(ctx context.Context) (response *http.Response, transport io.Closer, err error) {
			request, err := r.cloneRequest(ctx)
			if err != nil {
				return nil, nil, err
			}
			echDialer := &net.Dialer{Timeout: handshakeTimeout}
			echTransport := &http.Transport{
				DisableKeepAlives: true,
				DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
					return dialDirectGuarded(ctx, echDialer, network, addr)
				},
				TLSHandshakeTimeout:   handshakeTimeout,
				ResponseHeaderTimeout: handshakeTimeout,
			}
			transport = h1TransportCloser{echTransport}
			echClient := &http.Client{
				Transport:     echTransport,
				CheckRedirect: validateRedirectPolicy,
			}
			echTransport.DialTLSContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
				domain := addr
				if host, _, _ := net.SplitHostPort(addr); host != "" {
					domain = host
				}
				c, err := dialDirectGuarded(ctx, echDialer, network, addr)
				if err != nil {
					return c, err
				}
				tlsConfig := tlsCfg.Clone()
				// Restrict ALPN to HTTP/1.1 because echTransport is an H1 transport
				// without H2 frame decoding. Allowing H2 ALPN causes servers to send
				// HTTP/2 SETTINGS frames, which triggers 'malformed HTTP response'.
				tlsConfig.NextProtos = []string{"http/1.1"}
				echTls := ech.NewECHClientConfig(domain, tlsConfig, currentLocalDNSTransport())
				tlsConn, err := echTls.Client(ctx, c)
				if err != nil {
					_ = c.Close()
					return nil, err
				}
				hsCtx, hsCancel := context.WithTimeout(ctx, handshakeTimeout)
				err = tlsConn.HandshakeContext(hsCtx)
				hsCancel()
				if err != nil {
					_ = tlsConn.Close()
					return nil, err
				}
				return tlsConn, nil
			}
			response, err = echClient.Do(request)
			return
		},
		// H3 HTTPS
		func(ctx context.Context) (response *http.Response, transport io.Closer, err error) {
			request, err := r.cloneRequest(ctx)
			if err != nil {
				return nil, nil, err
			}
			idleTimeout := 30 * time.Second
			if r.timeout > idleTimeout {
				idleTimeout = r.timeout
			}
			h3Transport := &http3.Transport{
				TLSClientConfig: tlsCfg.Clone(),
				QUICConfig: &quic.Config{
					HandshakeIdleTimeout: handshakeTimeout,
					MaxIdleTimeout:       idleTimeout,
				},
				Dial: func(ctx context.Context, addr string, tlsCfg *tls.Config, cfg *quic.Config) (*quic.Conn, error) {
					if !requiresPublicDialAddr(ctx) {
						return quic.DialAddrEarly(ctx, addr, tlsCfg, cfg)
					}
					targets, err := resolvePublicDialAddresses(ctx, addr)
					if err != nil {
						return nil, err
					}
					var lastErr error
					for _, target := range targets {
						conn, dialErr := quic.DialAddrEarly(ctx, target, tlsCfg, cfg)
						if dialErr == nil {
							return conn, nil
						}
						lastErr = dialErr
					}
					return nil, lastErr
				},
			}
			transport = h3Transport
			h3Client := &http.Client{
				Transport:     h3Transport,
				CheckRedirect: validateRedirectPolicy,
			}
			response, err = h3Client.Do(request)
			return
		},
	}

	if r.request.URL.Scheme == "http" {
		funcs = funcs[:1]
	}

	return r.raceDirectRequests(funcs)
}

func (r *httpRequest) raceDirectRequests(funcs []requestFunc) (HTTPResponse, error) {
	if len(funcs) == 0 {
		return nil, errors.New("all HTTP transports failed")
	}
	type result struct {
		idx       int
		response  *http.Response
		transport io.Closer
		cancel    context.CancelFunc
		err       error
	}
	resultCh := make(chan result, len(funcs))
	var finalErr error
	var mu sync.Mutex

	candCancels := make([]context.CancelFunc, len(funcs))
	for i := range funcs {
		candCtx, candCancel := context.WithCancel(r.request.Context())
		candCancels[i] = candCancel
		idx := i
		fn := funcs[i]
		go func() {
			var t string
			switch idx {
			case 0:
				t = "http(s)"
			case 1:
				t = "h3"
			default:
				t = fmt.Sprintf("transport-%d", idx)
			}

			sent := false
			sendResult := func(res result) {
				if !sent {
					sent = true
					resultCh <- res
				}
			}

			defer device.DeferPanicToError("http", func(panicErr error) {
				log.Println(panicErr)
				candCancel()
				mu.Lock()
				finalErr = errors.Join(finalErr, fmt.Errorf("%s: %w", t, panicErr))
				mu.Unlock()
				sendResult(result{idx: idx, err: panicErr})
			})

			rsp, transport, headerCancel, err := doWithHeaderTimeout(candCtx, r.timeout, fn)
			if rsp == nil || err != nil {
				if headerCancel != nil {
					headerCancel()
				}
				candCancel()
				if rsp != nil && rsp.Body != nil {
					_ = rsp.Body.Close()
				}
				if transport != nil {
					_ = transport.Close()
				}
				if err == nil {
					err = errors.New("request returned no response")
				}
				mu.Lock()
				finalErr = errors.Join(finalErr, fmt.Errorf("%s: %w", t, err))
				mu.Unlock()
				sendResult(result{idx: idx, err: err})
				return
			}

			combinedCancel := func() {
				if headerCancel != nil {
					headerCancel()
				}
				candCancel()
			}

			if rsp.StatusCode != http.StatusOK {
				hr := &httpResponse{Response: rsp, transportCloser: transport, cancelFunc: combinedCancel}
				statusErr := &httpStatusError{StatusCode: rsp.StatusCode, Message: hr.errorString()}
				err = fmt.Errorf("%s: %w", t, statusErr)
				hr.closeResources()
				mu.Lock()
				finalErr = errors.Join(finalErr, err)
				mu.Unlock()
				sendResult(result{idx: idx, err: err})
				return
			}
			sendResult(result{idx: idx, response: rsp, transport: transport, cancel: combinedCancel})
		}()
	}

	for received := 0; received < len(funcs); received++ {
		res := <-resultCh
		if res.response != nil {
			// Cancel losing in-flight transports without cancelling the winner's body read context.
			for j, c := range candCancels {
				if j != res.idx && c != nil {
					c()
				}
			}
			// Drain remaining candidates asynchronously so a slow/hung loser cannot block the winner.
			if remaining := len(funcs) - received - 1; remaining > 0 {
				go func(left int) {
					for k := 0; k < left; k++ {
						extra := <-resultCh
						if extra.cancel != nil {
							extra.cancel()
						}
						if extra.response != nil && extra.response.Body != nil {
							_ = extra.response.Body.Close()
						}
						if extra.transport != nil {
							_ = extra.transport.Close()
						}
					}
				}(remaining)
			}
			return &httpResponse{Response: res.response, transportCloser: res.transport, cancelFunc: res.cancel}, nil
		}
	}

	for _, c := range candCancels {
		if c != nil {
			c()
		}
	}
	mu.Lock()
	err := finalErr
	mu.Unlock()
	if err == nil {
		err = errors.New("all HTTP transports failed")
	}
	return nil, err
}

type httpResponse struct {
	*http.Response

	transportCloser   io.Closer
	cancelFunc        context.CancelFunc
	bodyReadTimeout   time.Duration
	streamReadTimeout time.Duration

	getContentOnce sync.Once
	closeBodyOnce  sync.Once
	content        []byte
	contentError   error
}

// armReadDeadline starts a watchdog timer that closes the response body and
// underlying transport if a read exceeds timeout, preventing slow-drip servers
// from hanging callers indefinitely.
func (h *httpResponse) armReadDeadline(timeout time.Duration) (stop func(), didTimeout func() bool) {
	var timedOut atomic.Bool
	if timeout <= 0 {
		return func() {}, timedOut.Load
	}
	timer := time.AfterFunc(timeout, func() {
		timedOut.Store(true)
		h.closeResources()
	})
	return func() { timer.Stop() }, timedOut.Load
}

// errorString formats a bounded diagnostic message for non-200 HTTP responses.
// It reads at most maxErrorBodyBytes (4 KiB) within errorSnippetReadTimeout so
// oversized or stalled error bodies cannot exhaust memory or block execution.
func (h *httpResponse) errorString() string {
	defer h.closeResources()
	if h.Body == nil {
		return fmt.Sprint("HTTP ", h.Status)
	}
	stopDeadline, didTimeout := h.armReadDeadline(errorSnippetReadTimeout)
	defer stopDeadline()

	rawSnippet, readErr := io.ReadAll(io.LimitReader(h.Body, maxErrorBodyBytes))
	if didTimeout() || (readErr != nil && len(rawSnippet) == 0) {
		return fmt.Sprint("HTTP ", h.Status)
	}
	content := string(rawSnippet)
	if len(content) > 100 {
		content = content[:100] + " ..."
	}
	return fmt.Sprint("HTTP ", h.Status, ": ", content)
}

func (h *httpResponse) GetFinalURL() *StringBox {
	if h != nil && h.Response != nil && h.Response.Request != nil && h.Response.Request.URL != nil {
		return wrapString(h.Response.Request.URL.String())
	}
	return wrapString("")
}

func (h *httpResponse) GetHeader(key string) *StringBox {
	return wrapString(h.Header.Get(key))
}

func (h *httpResponse) GetContent() ([]byte, error) {
	return h.GetContentWithLimit(DefaultHTTPResponseMaxSize)
}

// GetContentWithLimit reads the entire response body into memory up to maxBytes
// within the configured body read timeout.
//
// Parameters:
//   - maxBytes: Maximum permitted payload size in bytes (negative values clamp to 0).
//
// Returns the payload bytes, ErrHTTPResponseTooLarge when the body exceeds
// maxBytes, or errBodyReadTimeout when reading exceeds the body deadline.
func (h *httpResponse) GetContentWithLimit(maxBytes int64) ([]byte, error) {
	h.getContentOnce.Do(func() {
		defer h.closeResources()
		if maxBytes < 0 {
			maxBytes = 0
		}
		timeout := h.bodyReadTimeout
		if timeout <= 0 {
			timeout = defaultBodyReadTimeout
		}
		stopDeadline, didTimeout := h.armReadDeadline(timeout)
		defer stopDeadline()

		h.content, h.contentError = io.ReadAll(io.LimitReader(h.Body, maxBytes+1))
		if didTimeout() {
			h.content = nil
			h.contentError = errBodyReadTimeout
			return
		}
		if h.contentError == nil && int64(len(h.content)) > maxBytes {
			h.content = nil
			h.contentError = ErrHTTPResponseTooLarge
		}
	})
	return h.content, h.contentError
}

func (h *httpResponse) Close() {
	if h == nil {
		return
	}
	h.closeResources()
}

// closeResources closes the response body and the underlying transport (if any).
// It is safe to call multiple times.
func (h *httpResponse) closeResources() {
	h.closeBodyOnce.Do(func() {
		if h.Body != nil {
			_ = h.Body.Close()
		}
		if h.transportCloser != nil {
			_ = h.transportCloser.Close()
			h.transportCloser = nil
		}
		if h.cancelFunc != nil {
			h.cancelFunc()
			h.cancelFunc = nil
		}
	})
}

func (h *httpResponse) GetContentString() (*StringBox, error) {
	content, err := h.getContentString()
	if err != nil {
		return nil, err
	}
	return wrapString(content), nil
}

func (h *httpResponse) getContentString() (string, error) {
	content, err := h.GetContent()
	if err != nil {
		return "", err
	}
	return string(content), nil
}

func (h *httpResponse) WriteTo(path string) error {
	return h.WriteToWithLimit(path, DefaultHTTPResponseMaxSize)
}

// WriteToWithLimit streams the response body to path atomically via a temporary
// file and rename, enforcing both maxBytes and the configured streaming read
// deadline.
//
// Parameters:
//   - path: Destination filesystem path to create/overwrite.
//   - maxBytes: Maximum permitted payload size in bytes (negative values clamp to 0).
//
// Returns nil on success, ErrHTTPResponseTooLarge when payload exceeds maxBytes,
// errBodyReadTimeout on deadline expiry, or any underlying I/O error.
func (h *httpResponse) WriteToWithLimit(path string, maxBytes int64) error {
	defer h.closeResources()
	parentDir := filepath.Dir(path)
	if err := os.MkdirAll(parentDir, 0o755); err != nil {
		return err
	}
	tmpFile, err := os.CreateTemp(parentDir, "."+filepath.Base(path)+".*.tmp")
	if err != nil {
		return err
	}
	tmpPath := tmpFile.Name()
	renamed := false
	defer func() {
		if !renamed {
			_ = os.Remove(tmpPath)
		}
	}()
	if maxBytes < 0 {
		maxBytes = 0
	}
	timeout := h.streamReadTimeout
	if timeout <= 0 {
		timeout = defaultStreamReadTimeout
	}
	stopDeadline, didTimeout := h.armReadDeadline(timeout)
	defer stopDeadline()

	written, copyErr := io.Copy(tmpFile, io.LimitReader(h.Body, maxBytes+1))
	closeErr := tmpFile.Close()
	if didTimeout() {
		return errBodyReadTimeout
	}
	if copyErr != nil {
		return copyErr
	}
	if closeErr != nil {
		return closeErr
	}
	if written > maxBytes {
		return ErrHTTPResponseTooLarge
	}
	if err := os.Rename(tmpPath, path); err != nil {
		return err
	}
	renamed = true
	return nil
}
