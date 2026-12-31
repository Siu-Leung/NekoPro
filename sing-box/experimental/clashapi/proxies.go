package clashapi

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/urltest"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/protocol/group"
	"github.com/sagernet/sing/common"
	E "github.com/sagernet/sing/common/exceptions"
	F "github.com/sagernet/sing/common/format"
	"github.com/sagernet/sing/common/json/badjson"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	"github.com/go-chi/chi/v5"
	"github.com/go-chi/render"
)

func proxyRouter(server *Server, router adapter.Router) http.Handler {
	r := chi.NewRouter()
	r.Get("/", getProxies(server))

	r.Route("/{name}", func(r chi.Router) {
		r.Use(parseProxyName, findProxyByName(server))
		r.Get("/", getProxy(server))
		r.Get("/delay", getProxyDelay(server))
		r.Put("/", updateProxy)
	})
	return r
}

func parseProxyName(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		name := getEscapeParam(r, "name")
		ctx := context.WithValue(r.Context(), CtxKeyProxyName, name)
		next.ServeHTTP(w, r.WithContext(ctx))
	})
}

func findProxyByName(server *Server) func(next http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			name := r.Context().Value(CtxKeyProxyName).(string)
			var proxy adapter.Outbound
			var exist bool
			if name == "GLOBAL" {
				proxy = server.outbound.Default()
				exist = proxy != nil
			} else {
				proxy, exist = server.outbound.Outbound(name)
			}
			if !exist {
				render.Status(r, http.StatusNotFound)
				render.JSON(w, r, ErrNotFound)
				return
			}
			ctx := context.WithValue(r.Context(), CtxKeyProxy, proxy)
			next.ServeHTTP(w, r.WithContext(ctx))
		})
	}
}

func proxyInfo(server *Server, detour adapter.Outbound) *badjson.JSONObject {
	var info badjson.JSONObject
	var clashType string
	switch detour.Type() {
	case C.TypeBlock:
		clashType = "Reject"
	default:
		clashType = C.ProxyDisplayName(detour.Type())
	}
	info.Put("type", clashType)
	info.Put("name", detour.Tag())
	info.Put("udp", common.Contains(detour.Network(), N.NetworkUDP))
	delayHistory := server.urlTestHistory.LoadURLTestHistory(group.RealTag(detour, N.NetworkTCP))
	if delayHistory != nil {
		info.Put("history", []*adapter.URLTestHistory{delayHistory})
	} else {
		info.Put("history", []*adapter.URLTestHistory{})
	}
	if group, isGroup := detour.(adapter.OutboundGroup); isGroup {
		var now string
		if selected := group.Selected(N.NetworkTCP); selected != nil {
			now = selected.Tag()
		}
		info.Put("now", now)
		info.Put("all", group.All())
	}
	return &info
}

func getProxies(server *Server) func(w http.ResponseWriter, r *http.Request) {
	return func(w http.ResponseWriter, r *http.Request) {
		var proxyMap badjson.JSONObject
		outbounds := common.Filter(server.outbound.Outbounds(), func(detour adapter.Outbound) bool {
			return detour.Tag() != ""
		})
		if server.endpoint != nil {
			outbounds = append(outbounds, common.Map(common.Filter(server.endpoint.Endpoints(), func(detour adapter.Endpoint) bool {
				return detour.Tag() != ""
			}), func(it adapter.Endpoint) adapter.Outbound {
				return it
			})...)
		}

		allProxies := make([]string, 0, len(outbounds))

		for _, detour := range outbounds {
			switch detour.Type() {
			case C.TypeDirect, C.TypeBlock, C.TypeDNS:
				continue
			}
			allProxies = append(allProxies, detour.Tag())
		}

		defaultTag := ""
		if def := server.outbound.Default(); def != nil {
			defaultTag = def.Tag()
		}

		sort.SliceStable(allProxies, func(i, j int) bool {
			return allProxies[i] == defaultTag
		})

		// fix clash dashboard
		proxyMap.Put("GLOBAL", map[string]any{
			"type":    "Fallback",
			"name":    "GLOBAL",
			"udp":     true,
			"history": []*adapter.URLTestHistory{},
			"all":     allProxies,
			"now":     defaultTag,
		})

		for i, detour := range outbounds {
			var tag string
			if detour.Tag() == "" {
				tag = F.ToString(i)
			} else {
				tag = detour.Tag()
			}
			proxyMap.Put(tag, proxyInfo(server, detour))
		}
		var responseMap badjson.JSONObject
		responseMap.Put("proxies", &proxyMap)
		response, err := responseMap.MarshalJSON()
		if err != nil {
			render.Status(r, http.StatusInternalServerError)
			render.JSON(w, r, newError(err.Error()))
			return
		}
		w.Write(response)
	}
}

func getProxy(server *Server) func(w http.ResponseWriter, r *http.Request) {
	return func(w http.ResponseWriter, r *http.Request) {
		proxy := r.Context().Value(CtxKeyProxy).(adapter.Outbound)
		response, err := proxyInfo(server, proxy).MarshalJSON()
		if err != nil {
			render.Status(r, http.StatusInternalServerError)
			render.JSON(w, r, newError(err.Error()))
			return
		}
		w.Write(response)
	}
}

type UpdateProxyRequest struct {
	Name string `json:"name"`
}

func updateProxy(w http.ResponseWriter, r *http.Request) {
	rawBody, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 64<<10))
	if err != nil {
		var maxBytesErr *http.MaxBytesError
		if errors.As(err, &maxBytesErr) {
			render.Status(r, http.StatusRequestEntityTooLarge)
			render.JSON(w, r, newError("request body too large"))
			return
		}
		render.Status(r, http.StatusBadRequest)
		render.JSON(w, r, ErrBadRequest)
		return
	}
	req := UpdateProxyRequest{}
	if err := json.Unmarshal(rawBody, &req); err != nil {
		render.Status(r, http.StatusBadRequest)
		render.JSON(w, r, ErrBadRequest)
		return
	}

	proxy := r.Context().Value(CtxKeyProxy).(adapter.Outbound)
	selector, ok := proxy.(*group.Selector)
	if !ok {
		render.Status(r, http.StatusBadRequest)
		render.JSON(w, r, newError("Must be a Selector"))
		return
	}

	if !selector.SelectOutbound(req.Name) {
		render.Status(r, http.StatusBadRequest)
		render.JSON(w, r, newError("Selector update error: not found"))
		return
	}

	render.NoContent(w, r)
}

func groupContains(outboundManager adapter.OutboundManager, outboundGroup adapter.OutboundGroup, tag string, visited map[string]bool) bool {
	for _, memberTag := range outboundGroup.All() {
		if memberTag == tag {
			return true
		}
		member, loaded := outboundManager.Outbound(memberTag)
		if !loaded {
			continue
		}
		if group.RealTag(member, N.NetworkTCP) == tag {
			return true
		}
		memberGroup, isGroup := member.(adapter.OutboundGroup)
		if !isGroup || visited[memberTag] {
			continue
		}
		visited[memberTag] = true
		if groupContains(outboundManager, memberGroup, tag, visited) {
			return true
		}
	}
	return false
}

const (
	defaultDelayTestTimeoutMs = 5000
	minDelayTestTimeoutMs     = 100
	maxDelayTestTimeoutMs     = 60000
)

func parseDelayTestTimeout(raw string) time.Duration {
	if raw == "" {
		return defaultDelayTestTimeoutMs * time.Millisecond
	}
	timeout, err := strconv.ParseInt(raw, 10, 64)
	if err != nil {
		if errors.Is(err, strconv.ErrRange) && timeout > 0 {
			return maxDelayTestTimeoutMs * time.Millisecond
		}
		return defaultDelayTestTimeoutMs * time.Millisecond
	}
	if timeout <= 0 {
		return defaultDelayTestTimeoutMs * time.Millisecond
	}
	if timeout < minDelayTestTimeoutMs {
		timeout = minDelayTestTimeoutMs
	} else if timeout > maxDelayTestTimeoutMs {
		timeout = maxDelayTestTimeoutMs
	}
	return time.Duration(timeout) * time.Millisecond
}

func isDisallowedDelayTestHost(host string) bool {
	return host == "localhost" ||
		strings.HasSuffix(host, ".localhost") ||
		strings.HasSuffix(host, ".local") ||
		strings.HasSuffix(host, ".internal")
}

func validateDelayTestURL(ctx context.Context, rawURL string, server *Server, checkDirectDNS bool) error {
	_, _, err := validateDelayTestURLWithIPs(ctx, rawURL, server, checkDirectDNS)
	return err
}

func validateDelayTestURLWithIPs(ctx context.Context, rawURL string, server *Server, checkDirectDNS bool) (string, []netip.Addr, error) {
	if rawURL == "" {
		return "", nil, nil
	}
	trimmed := strings.TrimSpace(rawURL)
	if trimmed == "" || trimmed != rawURL {
		return "", nil, E.New("invalid delay test url")
	}
	for i := 0; i < len(trimmed); i++ {
		if trimmed[i] <= 0x20 || trimmed[i] == 0x7f {
			return "", nil, E.New("invalid control characters in delay test url")
		}
	}
	parsed, err := url.Parse(trimmed)
	if err != nil || parsed == nil {
		return "", nil, E.New("invalid delay test url: ", err)
	}
	if !strings.EqualFold(parsed.Scheme, "http") && !strings.EqualFold(parsed.Scheme, "https") {
		return "", nil, E.New("delay test url must use http or https")
	}
	if parsed.User != nil {
		return "", nil, E.New("delay test url must not contain credentials")
	}
	host := strings.ToLower(strings.TrimSuffix(parsed.Hostname(), "."))
	if host == "" {
		return "", nil, E.New("delay test url missing host")
	}
	if isDisallowedDelayTestHost(host) {
		return "", nil, E.New("delay test url host is not allowed: ", host)
	}
	if ip, parseErr := netip.ParseAddr(host); parseErr == nil {
		if isDisallowedExternalUIIP(ip) {
			return "", nil, E.New("delay test url IP is not publicly routable: ", host)
		}
		return host, []netip.Addr{ip.Unmap()}, nil
	}
	if checkDirectDNS && server != nil {
		publicIPs, resolveErr := server.resolvePublicHostIPs(ctx, host)
		if resolveErr != nil {
			return "", nil, resolveErr
		}
		return host, publicIPs, nil
	}
	return host, nil, nil
}

// publicIPPinnedOutbound wraps a C.TypeDirect outbound during Clash API delay
// tests so it can only dial the validated public IPs resolved up front, closing
// split-DNS / TTL=0 DNS rebinding TOCTOU windows.
type publicIPPinnedOutbound struct {
	adapter.Outbound
	allowedHost string
	pinnedIPs   []netip.Addr
}

func (o *publicIPPinnedOutbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	if destination.IsIP() {
		if isDisallowedExternalUIIP(destination.Addr) {
			return nil, E.New("refusing direct delay test connection to non-public IP: ", destination.Addr.String())
		}
		return o.Outbound.DialContext(ctx, network, destination)
	}
	fqdn := strings.ToLower(strings.TrimSuffix(destination.Fqdn, "."))
	if fqdn != o.allowedHost || len(o.pinnedIPs) == 0 {
		return nil, E.New("refusing direct delay test connection to unvalidated host: ", destination.Fqdn)
	}
	var lastErr error
	for _, ip := range o.pinnedIPs {
		if isDisallowedExternalUIIP(ip) {
			continue
		}
		conn, err := o.Outbound.DialContext(ctx, network, M.SocksaddrFrom(ip, destination.Port))
		if err == nil {
			return conn, nil
		}
		lastErr = err
		if ctx.Err() != nil {
			break
		}
	}
	if lastErr != nil {
		return nil, lastErr
	}
	return nil, E.New("refusing direct delay test connection without public IP for ", destination.Fqdn)
}

func wrapDirectOutboundForDelay(ob adapter.Outbound, allowedHost string, pinnedIPs []netip.Addr) adapter.Outbound {
	if ob == nil || ob.Type() != C.TypeDirect || allowedHost == "" || len(pinnedIPs) == 0 {
		return ob
	}
	return &publicIPPinnedOutbound{
		Outbound:    ob,
		allowedHost: allowedHost,
		pinnedIPs:   pinnedIPs,
	}
}

type pinnedDirectOutboundManager struct {
	adapter.OutboundManager
	allowedHost string
	pinnedIPs   []netip.Addr
}

func (m *pinnedDirectOutboundManager) Outbound(tag string) (adapter.Outbound, bool) {
	ob, ok := m.OutboundManager.Outbound(tag)
	if !ok {
		return nil, false
	}
	return wrapDirectOutboundForDelay(ob, m.allowedHost, m.pinnedIPs), true
}

func wrapDirectOutboundManagerForDelay(mgr adapter.OutboundManager, allowedHost string, pinnedIPs []netip.Addr) adapter.OutboundManager {
	if mgr == nil || allowedHost == "" || len(pinnedIPs) == 0 {
		return mgr
	}
	return &pinnedDirectOutboundManager{
		OutboundManager: mgr,
		allowedHost:     allowedHost,
		pinnedIPs:       pinnedIPs,
	}
}

func getProxyDelay(server *Server) func(w http.ResponseWriter, r *http.Request) {
	return func(w http.ResponseWriter, r *http.Request) {
		if r.Context().Err() != nil {
			render.Status(r, http.StatusGatewayTimeout)
			render.JSON(w, r, ErrRequestTimeout)
			return
		}
		query := r.URL.Query()
		testURL := query.Get("url")
		timeout := parseDelayTestTimeout(query.Get("timeout"))

		proxy := r.Context().Value(CtxKeyProxy).(adapter.Outbound)
		realTag := group.RealTag(proxy, N.NetworkTCP)
		targetProxy := proxy
		if realTag != "" && realTag != proxy.Tag() {
			if leaf, loaded := server.outbound.Outbound(realTag); loaded {
				targetProxy = leaf
			}
		}

		ctx, cancel := context.WithTimeout(r.Context(), timeout)
		defer cancel()

		allowedHost, pinnedIPs, validateErr := validateDelayTestURLWithIPs(ctx, testURL, server, targetProxy.Type() == C.TypeDirect)
		if validateErr != nil {
			render.Status(r, http.StatusBadRequest)
			render.JSON(w, r, newError(validateErr.Error()))
			return
		}
		if targetProxy.Type() == C.TypeDirect {
			targetProxy = wrapDirectOutboundForDelay(targetProxy, allowedHost, pinnedIPs)
		}

		delay, err := urltest.URLTest(ctx, testURL, targetProxy)
		defer func() {
			if realTag == "" {
				return
			}
			if err != nil {
				server.urlTestHistory.DeleteURLTestHistory(realTag)
			} else {
				server.urlTestHistory.StoreURLTestHistory(realTag, &adapter.URLTestHistory{
					Time:  time.Now(),
					Delay: delay,
				})
			}
			for _, detour := range server.outbound.Outbounds() {
				urlTestGroup, isURLTestGroup := detour.(adapter.URLTestGroup)
				if !isURLTestGroup {
					continue
				}
				if !groupContains(server.outbound, urlTestGroup, realTag, map[string]bool{detour.Tag(): true}) {
					continue
				}
				urlTestGroup.PerformUpdateCheck()
			}
		}()

		if ctx.Err() != nil {
			render.Status(r, http.StatusGatewayTimeout)
			render.JSON(w, r, ErrRequestTimeout)
			return
		}

		if err != nil || delay == 0 {
			render.Status(r, http.StatusServiceUnavailable)
			render.JSON(w, r, newError("An error occurred in the delay test"))
			return
		}

		render.JSON(w, r, render.M{
			"delay": delay,
		})
	}
}
