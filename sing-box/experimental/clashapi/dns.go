package clashapi

import (
	"context"
	"net/http"
	"strings"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"

	"github.com/go-chi/chi/v5"
	"github.com/go-chi/render"
	"github.com/miekg/dns"
)

func dnsRouter(router adapter.DNSRouter) http.Handler {
	r := chi.NewRouter()
	r.Get("/query", queryDNS(router))
	return r
}

func queryDNS(router adapter.DNSRouter) func(w http.ResponseWriter, r *http.Request) {
	return func(w http.ResponseWriter, r *http.Request) {
		name := r.URL.Query().Get("name")
		qTypeStr := r.URL.Query().Get("type")
		if qTypeStr == "" {
			qTypeStr = "A"
		}

		qType, exist := dns.StringToType[qTypeStr]
		if !exist {
			render.Status(r, http.StatusBadRequest)
			render.JSON(w, r, newError("invalid query type"))
			return
		}

		ctx, cancel := context.WithTimeout(r.Context(), C.DNSTimeout)
		defer cancel()

		msg := dns.Msg{}
		msg.SetQuestion(dns.Fqdn(name), qType)
		resp, err := router.Exchange(ctx, &msg, adapter.DNSQueryOptions{DisableReverseMapping: true})
		if err != nil {
			render.Status(r, http.StatusInternalServerError)
			render.JSON(w, r, newError(err.Error()))
			return
		}

		responseData := render.M{
			"Status":   resp.Rcode,
			"Question": resp.Question,
			"Server":   "internal",
			"TC":       resp.Truncated,
			"RD":       resp.RecursionDesired,
			"RA":       resp.RecursionAvailable,
			"AD":       resp.AuthenticatedData,
			"CD":       resp.CheckingDisabled,
		}

		rrs2Json := func(rrs []dns.RR) []render.M {
			result := make([]render.M, 0, len(rrs))
			for _, rr := range rrs {
				if rr == nil {
					continue
				}
				header := rr.Header()
				if header == nil || header.Rrtype == dns.TypeOPT {
					continue
				}
				result = append(result, render.M{
					"name": header.Name,
					"type": header.Rrtype,
					"TTL":  header.Ttl,
					"data": strings.TrimPrefix(rr.String(), header.String()),
				})
			}
			return result
		}

		if answers := rrs2Json(resp.Answer); len(answers) > 0 {
			responseData["Answer"] = answers
		}
		if authorities := rrs2Json(resp.Ns); len(authorities) > 0 {
			responseData["Authority"] = authorities
		}
		if additionals := rrs2Json(resp.Extra); len(additionals) > 0 {
			responseData["Additional"] = additionals
		}

		render.JSON(w, r, responseData)
	}
}
