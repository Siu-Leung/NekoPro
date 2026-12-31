package libcore

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"libcore/device"
	"libcore/netsafe"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
	"time"

	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/constant"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

const (
	defaultProbeTimeout   = 10 * time.Second
	maxProbeTimeout       = 30 * time.Second
	defaultProbeMaxBytes  = 16 << 10
	hardProbeMaxBytesCap  = 1 << 20
	defaultDNSLookupTimer = 6 * time.Second
)

// resolveStrictProxyDialer locates the proxy outbound or endpoint inside instance
// (preferring explicit "proxy" tag, falling back to Default() only for custom
// full-config profiles without a "proxy" tag), unwraps adapter.OutboundGroup
// chains iteratively with cycle detection, and rejects direct/block/dns leaves
// so node exit probes and speed tests never leak onto the physical network.
//
// Parameters:
//   - instance: Running sing-box instance to inspect.
//
// Returns the verified leaf proxy adapter.Outbound or an error if unavailable.
func resolveStrictProxyDialer(instance *box.Box) (adapter.Outbound, error) {
	if instance == nil {
		return nil, errors.New("nil sing-box instance")
	}
	if proxyOutbound, ok := instance.Outbound().Outbound("proxy"); ok {
		return unwrapStrictProxyLeaf(instance, proxyOutbound)
	}
	if proxyEndpoint, ok := instance.Endpoint().Get("proxy"); ok {
		return unwrapStrictProxyLeaf(instance, proxyEndpoint)
	}
	if defaultOutbound := instance.Outbound().Default(); defaultOutbound != nil {
		return unwrapStrictProxyLeaf(instance, defaultOutbound)
	}
	return nil, errors.New("proxy outbound or endpoint not found")
}

type legacyNowGroup interface {
	Now() string
}

func unwrapStrictProxyLeaf(instance *box.Box, root adapter.Outbound) (adapter.Outbound, error) {
	if root == nil {
		return nil, errors.New("nil proxy outbound")
	}
	visited := make(map[string]struct{})
	current := root
	for {
		if isForbiddenProbeOutboundType(current.Type()) {
			return nil, fmt.Errorf("refusing non-proxy outbound type %q", current.Type())
		}
		if tag := current.Tag(); tag != "" {
			if _, seen := visited[tag]; seen {
				return nil, fmt.Errorf("outbound group cycle detected at %q", tag)
			}
			visited[tag] = struct{}{}
		}
		groupOut, isGroup := current.(adapter.OutboundGroup)
		if !isGroup {
			return current, nil
		}
		var (
			next    adapter.Outbound
			nextTag string
		)
		if nowGroup, ok := current.(legacyNowGroup); ok {
			nextTag = nowGroup.Now()
		} else if selected := groupOut.Selected(N.NetworkTCP); selected != nil {
			next = selected
			nextTag = selected.Tag()
		}
		if nextTag != "" && instance != nil {
			if out, ok := instance.Outbound().Outbound(nextTag); ok {
				current = out
				continue
			}
			if ep, ok := instance.Endpoint().Get(nextTag); ok {
				current = ep
				continue
			}
		}
		if next == nil {
			return nil, fmt.Errorf("outbound group %q has no selected outbound", current.Tag())
		}
		current = next
	}
}

func isForbiddenProbeOutboundType(outboundType string) bool {
	switch strings.ToLower(strings.TrimSpace(outboundType)) {
	case "", constant.TypeDirect, constant.TypeBlock, constant.TypeDNS:
		return true
	default:
		return false
	}
}

// FetchHttpsJson performs a bounded, redirect-free HTTPS GET exclusively over
// this BoxInstance's "proxy" outbound or WireGuard endpoint.
//
// Parameters:
//   - targetUrl: HTTPS endpoint URL to query (e.g., GeoIP/ASN JSON API).
//   - userAgent: Explicit User-Agent header value to avoid WAF blocks on default Go UA.
//   - maxBytes: Maximum response body size in bytes (clamped to [1, 1 MiB]).
//   - timeoutMs: Overall request timeout in milliseconds (clamped to [500ms, 30s]).
//
// Returns the raw response body bytes on HTTP 2xx, or an error on validation,
// transport, status, or size failure.
func (b *BoxInstance) FetchHttpsJson(targetUrl string, userAgent string, maxBytes int64, timeoutMs int32) (payload []byte, err error) {
	defer device.DeferPanicToError("box.FetchHttpsJson", func(panicErr error) { err = panicErr })

	if b == nil {
		return nil, errors.New("box instance is not initialized")
	}
	parsedURL, err := validateProbeHttpsUrl(targetUrl)
	if err != nil {
		return nil, err
	}
	rawBox, instCtx, release, err := b.acquireActiveBox()
	if err != nil {
		return nil, err
	}
	defer release()

	proxyDialer, err := resolveStrictProxyDialer(rawBox)
	if err != nil {
		return nil, err
	}

	timeout := normalizeProbeTimeout(timeoutMs, defaultProbeTimeout)
	limit := normalizeProbeMaxBytes(maxBytes)

	transport := &http.Transport{
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			return proxyDialer.DialContext(ctx, network, M.ParseSocksaddr(addr))
		},
		TLSHandshakeTimeout:   timeout,
		ResponseHeaderTimeout: timeout,
		DisableKeepAlives:     true,
	}
	if roots := currentRootCAs(); roots != nil {
		transport.TLSClientConfig = &tls.Config{RootCAs: roots}
	}
	httpClient := &http.Client{
		Transport: transport,
		Timeout:   timeout,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			// WHY: Attribution and exit probes must never follow redirects to untrusted or cleartext origins.
			return http.ErrUseLastResponse
		},
	}
	defer httpClient.CloseIdleConnections()

	parentCtx := context.Background()
	if instCtx != nil {
		parentCtx = instCtx
	}
	ctx, cancel := context.WithTimeout(parentCtx, timeout)
	defer cancel()

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, parsedURL.String(), nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/json, text/plain;q=0.8")
	if trimmedUA := strings.TrimSpace(userAgent); trimmedUA != "" {
		req.Header.Set("User-Agent", trimmedUA)
	}

	resp, err := httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()

	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("unexpected HTTP status %d", resp.StatusCode)
	}
	if resp.ContentLength > limit {
		return nil, fmt.Errorf("response exceeds %d bytes", limit)
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > limit {
		return nil, fmt.Errorf("response body exceeded %d bytes", limit)
	}
	return data, nil
}

// LookupDomainWithTag resolves a node hostname using a named DNS transport
// registered inside this BoxInstance (supporting https, h3, tls, quic, udp,
// tcp, and fallback group resolvers) and returns the first usable IP literal.
//
// Parameters:
//   - domain: Node server hostname to resolve.
//   - transportTag: Optional DNS server tag (e.g. "dns-group-1" or "dns-direct"); uses Default() if blank.
//   - timeoutMs: Lookup timeout in milliseconds.
//
// Returns the resolved IP string, or an error when resolution fails or returns only unusable addresses.
func (b *BoxInstance) LookupDomainWithTag(domain string, transportTag string, timeoutMs int32) (resolved string, err error) {
	defer device.DeferPanicToError("box.LookupDomainWithTag", func(panicErr error) { err = panicErr })

	if b == nil {
		return "", errors.New("box DNS router is not initialized")
	}
	cleanDomain := strings.TrimSuffix(strings.TrimSpace(domain), ".")
	if cleanDomain == "" {
		return "", errors.New("empty domain")
	}
	if strings.Contains(cleanDomain, "%") {
		return "", errors.New("unusable literal address")
	}
	if literal, parseErr := netip.ParseAddr(strings.Trim(cleanDomain, "[]")); parseErr == nil {
		if isUsableLiteralAddr(literal) {
			return literal.Unmap().String(), nil
		}
		return "", errors.New("unusable literal address")
	}

	_, instCtx, release, err := b.acquireActiveBox()
	if err != nil {
		return "", err
	}
	defer release()

	if b.dnsRouter == nil || b.dnsTransportManager == nil {
		return "", errors.New("box DNS router is not initialized")
	}

	var transport adapter.DNSTransport
	if trimmedTag := strings.TrimSpace(transportTag); trimmedTag != "" {
		loaded, ok := b.dnsTransportManager.Transport(trimmedTag)
		if !ok {
			return "", fmt.Errorf("dns transport %q not found", trimmedTag)
		}
		transport = loaded
	} else {
		transport = b.dnsTransportManager.Default()
	}

	timeout := normalizeProbeTimeout(timeoutMs, defaultDNSLookupTimer)
	parentCtx := context.Background()
	if instCtx != nil {
		parentCtx = instCtx
	}
	ctx, cancel := context.WithTimeout(parentCtx, timeout)
	defer cancel()

	addrs, err := b.dnsRouter.Lookup(ctx, cleanDomain, adapter.DNSQueryOptions{
		Transport:    transport,
		DisableCache: true,
	})
	if err != nil {
		return "", err
	}
	if selected, ok := selectBestResolvedAddr(addrs); ok {
		return selected.String(), nil
	}
	return "", errors.New("no usable IP address returned")
}

func validateProbeHttpsUrl(rawURL string) (*url.URL, error) {
	parsed, err := url.Parse(strings.TrimSpace(rawURL))
	if err != nil {
		return nil, fmt.Errorf("invalid probe URL: %w", err)
	}
	if !strings.EqualFold(parsed.Scheme, "https") || parsed.Host == "" {
		return nil, errors.New("probe URL must be https with non-empty host")
	}
	if parsed.User != nil {
		return nil, errors.New("probe URL must not embed credentials")
	}
	return parsed, nil
}

func normalizeProbeTimeout(timeoutMs int32, fallback time.Duration) time.Duration {
	if timeoutMs <= 0 {
		return fallback
	}
	dur := time.Duration(timeoutMs) * time.Millisecond
	if dur < 500*time.Millisecond {
		return 500 * time.Millisecond
	}
	if dur > maxProbeTimeout {
		return maxProbeTimeout
	}
	return dur
}

func normalizeProbeMaxBytes(maxBytes int64) int64 {
	if maxBytes <= 0 {
		return defaultProbeMaxBytes
	}
	if maxBytes > hardProbeMaxBytesCap {
		return hardProbeMaxBytesCap
	}
	return maxBytes
}

func isUsableLiteralAddr(addr netip.Addr) bool {
	if !addr.IsValid() || addr.Zone() != "" || addr.IsUnspecified() || addr.IsLoopback() || addr.IsLinkLocalUnicast() || addr.IsLinkLocalMulticast() || addr.IsMulticast() {
		return false
	}
	unmapped := addr.Unmap()
	if unmapped.Is4() {
		octets := unmapped.As4()
		// Reject 0.0.0.0/8, FakeIP 198.18.0.0/15, and reserved >= 224.0.0.0/3.
		if octets[0] == 0 || octets[0] >= 224 {
			return false
		}
		if octets[0] == 198 && (octets[1] == 18 || octets[1] == 19) {
			return false
		}
		return true
	}
	if v4, ok := netsafe.EmbeddedIPv4(unmapped); ok {
		return isUsableLiteralAddr(v4)
	}
	// Reject deprecated/discard-only IPv6 prefixes while still allowing Tailscale/LAN ULA literals.
	if unmapped.IsPrivate() {
		return true
	}
	return netsafe.IsPublicUnicast(unmapped)
}

func isUsableResolvedAddr(addr netip.Addr) bool {
	if !isUsableLiteralAddr(addr) {
		return false
	}
	unmapped := addr.Unmap()
	if unmapped.Is4() {
		return true
	}
	// Reject IPv6 ULA fc00::/7 on DNS resolution results.
	octets := unmapped.As16()
	return (octets[0] & 0xFE) != 0xFC
}

func isPrivateOrCGNATAddr(addr netip.Addr) bool {
	unmapped := addr.Unmap()
	if v4, ok := netsafe.EmbeddedIPv4(unmapped); ok {
		return isPrivateOrCGNATAddr(v4)
	}
	if unmapped.IsPrivate() {
		return true
	}
	if unmapped.Is4() {
		octets := unmapped.As4()
		if octets[0] == 100 && (octets[1]&0xC0) == 0x40 {
			return true
		}
	}
	return false
}

// selectBestResolvedAddr prefers globally-routable public IPs over RFC1918/CGNAT
// addresses (mitigating split/injected private DNS poisoning records alongside real
// public IPs) while falling back to RFC1918/CGNAT when a domain resolves solely to
// private LAN or Tailscale addresses.
func selectBestResolvedAddr(addrs []netip.Addr) (netip.Addr, bool) {
	var firstPrivateFallback netip.Addr
	for _, addr := range addrs {
		if !addr.IsValid() || addr.Zone() != "" {
			continue
		}
		unmapped := addr.Unmap()
		if !isUsableResolvedAddr(unmapped) {
			continue
		}
		if !isPrivateOrCGNATAddr(unmapped) {
			return unmapped, true
		}
		if !firstPrivateFallback.IsValid() {
			firstPrivateFallback = unmapped
		}
	}
	if firstPrivateFallback.IsValid() {
		return firstPrivateFallback, true
	}
	return netip.Addr{}, false
}
