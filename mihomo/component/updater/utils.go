package updater

import (
	"context"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"runtime"
	"strings"
	"time"

	"github.com/metacubex/mihomo/component/ca"
	"github.com/metacubex/mihomo/component/dialer"
	mihomoHttp "github.com/metacubex/mihomo/component/http"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/listener/inner"

	"github.com/metacubex/http"
)

const defaultHttpTimeout = time.Second * 90

func downloadForBytes(rawURL string) ([]byte, error) {
	if err := validateExternalUIURL(rawURL); err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), defaultHttpTimeout)
	defer cancel()

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, strings.TrimSpace(rawURL), nil)
	if err != nil {
		return nil, err
	}
	if req.Header.Get("User-Agent") == "" {
		req.Header.Set("User-Agent", mihomoHttp.UA())
	}

	tlsConfig, err := ca.GetTLSConfig(ca.Option{})
	if err != nil {
		return nil, err
	}
	transport := &http.Transport{
		DisableKeepAlives:     runtime.GOOS == "android",
		MaxIdleConns:          16,
		IdleConnTimeout:       30 * time.Second,
		TLSHandshakeTimeout:   10 * time.Second,
		ExpectContinueTimeout: 10 * time.Second,
		TLSClientConfig:       tlsConfig,
		DialContext: func(ctx context.Context, network, address string) (net.Conn, error) {
			host, port, splitErr := net.SplitHostPort(address)
			if splitErr != nil {
				return nil, splitErr
			}
			cleanHost := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(host), "."))
			if cleanHost == "" || strings.Contains(cleanHost, "%") || cleanHost == "localhost" ||
				strings.HasSuffix(cleanHost, ".localhost") || strings.HasSuffix(cleanHost, ".local") {
				return nil, fmt.Errorf("external UI dial host is not allowed")
			}
			dialTarget := func(target string) (net.Conn, error) {
				if conn, innerErr := inner.HandleTcp(inner.GetTunnel(), target, ""); innerErr == nil {
					return conn, nil
				}
				return dialer.DialContext(ctx, network, target)
			}
			if ip, parseErr := netip.ParseAddr(cleanHost); parseErr == nil {
				if !isPublicExternalUIIP(ip) {
					return nil, fmt.Errorf("external UI dial IP is not publicly routable")
				}
				return dialTarget(net.JoinHostPort(ip.Unmap().String(), port))
			}
			// Always resolve and validate every IP before handing the target to inner.HandleTcp
			// or direct dialer so DNS rebinding cannot reach loopback/LAN/metadata endpoints.
			var (
				addrs     []netip.Addr
				lookupErr error
			)
			if resolver.DefaultResolver != nil {
				addrs, lookupErr = resolver.LookupIP(ctx, cleanHost)
			} else {
				addrs, lookupErr = net.DefaultResolver.LookupNetIP(ctx, "ip", cleanHost)
			}
			if lookupErr != nil {
				return nil, lookupErr
			}
			if len(addrs) == 0 {
				return nil, fmt.Errorf("external UI host resolved to no addresses")
			}
			for _, ip := range addrs {
				if !isPublicExternalUIIP(ip) {
					return nil, fmt.Errorf("external UI host resolved to non-public IP %s", ip)
				}
			}
			var lastErr error
			for _, ip := range addrs {
				conn, dialErr := dialTarget(net.JoinHostPort(ip.Unmap().String(), port))
				if dialErr == nil {
					return conn, nil
				}
				lastErr = dialErr
			}
			return nil, lastErr
		},
	}
	defer transport.CloseIdleConnections()

	client := http.Client{
		Transport: transport,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			if len(via) >= 10 {
				return fmt.Errorf("stopped after 10 redirects")
			}
			if req == nil || req.URL == nil {
				return fmt.Errorf("invalid redirect URL")
			}
			if err := validateExternalUIURL(req.URL.String()); err != nil {
				return err
			}
			// Strip sensitive headers on redirect.
			req.Header.Del("Authorization")
			req.Header.Del("Cookie")
			req.Header.Del("Referer")
			return nil
		},
	}
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()

	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, fmt.Errorf("UI download: HTTP %d", resp.StatusCode)
	}
	const limit = 64 << 20
	data, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	if len(data) > limit {
		return nil, fmt.Errorf("UI download exceeds 64 MiB")
	}
	return data, err
}

func saveFile(bytes []byte, path string) error {
	return os.WriteFile(path, bytes, 0o644)
}
