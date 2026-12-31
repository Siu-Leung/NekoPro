package clashapi

import (
	"context"
	"net/http"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/protocol/group"
	"github.com/sagernet/sing/common"
	"github.com/sagernet/sing/common/json/badjson"

	"github.com/go-chi/chi/v5"
	"github.com/go-chi/render"
)

func groupRouter(server *Server) http.Handler {
	r := chi.NewRouter()
	r.Get("/", getGroups(server))
	r.Route("/{name}", func(r chi.Router) {
		r.Use(parseProxyName, findProxyByName(server))
		r.Get("/", getGroup(server))
		r.Get("/delay", getGroupDelay(server))
	})
	return r
}

func buildGlobalGroup(server *Server) *badjson.JSONObject {
	outbounds := common.Filter(server.outbound.Outbounds(), func(detour adapter.Outbound) bool {
		return detour.Tag() != ""
	})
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
	globalGroup := badjson.JSONObject{}
	globalGroup.Put("type", "Fallback")
	globalGroup.Put("name", "GLOBAL")
	globalGroup.Put("udp", true)
	globalGroup.Put("history", []*adapter.URLTestHistory{})
	globalGroup.Put("all", allProxies)
	globalGroup.Put("now", defaultTag)
	return &globalGroup
}

func getGroups(server *Server) func(w http.ResponseWriter, r *http.Request) {
	return func(w http.ResponseWriter, r *http.Request) {
		groups := common.Map(common.Filter(server.outbound.Outbounds(), func(it adapter.Outbound) bool {
			_, isGroup := it.(adapter.OutboundGroup)
			return isGroup
		}), func(it adapter.Outbound) *badjson.JSONObject {
			return proxyInfo(server, it)
		})
		groups = append([]*badjson.JSONObject{buildGlobalGroup(server)}, groups...)
		render.JSON(w, r, render.M{
			"proxies": groups,
		})
	}
}

func getGroup(server *Server) func(w http.ResponseWriter, r *http.Request) {
	return func(w http.ResponseWriter, r *http.Request) {
		name := r.Context().Value(CtxKeyProxyName).(string)
		if name == "GLOBAL" {
			render.JSON(w, r, buildGlobalGroup(server))
			return
		}
		proxy := r.Context().Value(CtxKeyProxy).(adapter.Outbound)
		if _, ok := proxy.(adapter.OutboundGroup); ok {
			render.JSON(w, r, proxyInfo(server, proxy))
			return
		}
		render.Status(r, http.StatusNotFound)
		render.JSON(w, r, ErrNotFound)
	}
}

func outboundsCanReachDirectWithTestURL(outboundMgr adapter.OutboundManager, roots []adapter.Outbound, hasExplicitURL bool) bool {
	visited := make(map[string]bool)
	var walk func(outbounds []adapter.Outbound) bool
	walk = func(outbounds []adapter.Outbound) bool {
		for _, ob := range outbounds {
			if ob == nil {
				continue
			}
			if tag := ob.Tag(); tag != "" {
				if visited[tag] {
					continue
				}
				visited[tag] = true
			}
			if ob.Type() == C.TypeDirect {
				return true
			}
			if _, isURLTest := ob.(adapter.URLTestGroup); isURLTest && !hasExplicitURL {
				continue
			}
			if grp, isGroup := ob.(adapter.OutboundGroup); isGroup && outboundMgr != nil {
				members := make([]adapter.Outbound, 0, len(grp.All()))
				for _, memberTag := range grp.All() {
					if member, ok := outboundMgr.Outbound(memberTag); ok && member != nil {
						members = append(members, member)
					}
				}
				if walk(members) {
					return true
				}
			}
		}
		return false
	}
	return walk(roots)
}

func getGroupDelay(server *Server) func(w http.ResponseWriter, r *http.Request) {
	return func(w http.ResponseWriter, r *http.Request) {
		if r.Context().Err() != nil {
			render.Status(r, http.StatusGatewayTimeout)
			render.JSON(w, r, ErrRequestTimeout)
			return
		}
		name := r.Context().Value(CtxKeyProxyName).(string)
		query := r.URL.Query()
		testURL := query.Get("url")
		timeout := parseDelayTestTimeout(query.Get("timeout"))
		ctx, cancel := context.WithTimeout(r.Context(), timeout)
		defer cancel()
		if err := validateDelayTestURL(ctx, testURL, server, false); err != nil {
			render.Status(r, http.StatusBadRequest)
			render.JSON(w, r, newError(err.Error()))
			return
		}
		var err error

		if name == "GLOBAL" {
			outbounds := common.FilterNotNil(common.Map(server.outbound.Outbounds(), func(it adapter.Outbound) adapter.Outbound {
				switch it.Type() {
				case C.TypeDirect, C.TypeBlock, C.TypeDNS:
					return nil
				}
				return it
			}))
			outboundMgr := server.outbound
			if outboundsCanReachDirectWithTestURL(server.outbound, outbounds, testURL != "") {
				allowedHost, pinnedIPs, validateErr := validateDelayTestURLWithIPs(ctx, testURL, server, true)
				if validateErr != nil {
					render.Status(r, http.StatusBadRequest)
					render.JSON(w, r, newError(validateErr.Error()))
					return
				}
				outboundMgr = wrapDirectOutboundManagerForDelay(server.outbound, allowedHost, pinnedIPs)
			}
			result := group.URLTestOutbounds(ctx, outboundMgr, server.urlTestHistory, server.logger, outbounds, testURL, 0, true)
			render.JSON(w, r, result)
			return
		}

		proxy := r.Context().Value(CtxKeyProxy).(adapter.Outbound)
		outboundGroup, ok := proxy.(adapter.OutboundGroup)
		if !ok {
			render.Status(r, http.StatusNotFound)
			render.JSON(w, r, ErrNotFound)
			return
		}

		var result map[string]uint16
		if urlTestGroup, isURLTestGroup := outboundGroup.(adapter.URLTestGroup); isURLTestGroup && testURL == "" {
			result, err = urlTestGroup.URLTest(ctx)
		} else {
			outbounds := common.FilterNotNil(common.Map(outboundGroup.All(), func(it string) adapter.Outbound {
				itOutbound, _ := server.outbound.Outbound(it)
				return itOutbound
			}))
			outboundMgr := server.outbound
			if outboundsCanReachDirectWithTestURL(server.outbound, outbounds, testURL != "") {
				allowedHost, pinnedIPs, validateErr := validateDelayTestURLWithIPs(ctx, testURL, server, true)
				if validateErr != nil {
					render.Status(r, http.StatusBadRequest)
					render.JSON(w, r, newError(validateErr.Error()))
					return
				}
				outboundMgr = wrapDirectOutboundManagerForDelay(server.outbound, allowedHost, pinnedIPs)
				for i, ob := range outbounds {
					outbounds[i] = wrapDirectOutboundForDelay(ob, allowedHost, pinnedIPs)
				}
			}
			result = group.URLTestOutbounds(ctx, outboundMgr, server.urlTestHistory, server.logger, outbounds, testURL, 0, true)
		}

		if err != nil {
			render.Status(r, http.StatusGatewayTimeout)
			render.JSON(w, r, newError(err.Error()))
			return
		}

		render.JSON(w, r, result)
	}
}
