package dns

import (
	"bytes"
	"context"
	"io"
	"testing"

	"github.com/metacubex/http"
	D "github.com/miekg/dns"
)

type captureDoHRoundTripper struct {
	lastReq *http.Request
	respBuf []byte
}

func (rt *captureDoHRoundTripper) RoundTrip(req *http.Request) (*http.Response, error) {
	rt.lastReq = req
	return &http.Response{
		StatusCode: http.StatusOK,
		Body:       io.NopCloser(bytes.NewReader(rt.respBuf)),
		Header:     make(http.Header),
	}, nil
}

func TestDoHRawPathAndQueryPreservation(t *testing.T) {
	testCases := []struct {
		name            string
		input           string
		wantAddr        string
		wantEscapedPath string
		wantProxy       string
		wantQuery       map[string]string
	}{
		{
			name:            "percent-encoded slash in path segment",
			input:           "https://dns.example.com/profiles%2Foffice/dns-query",
			wantAddr:        "https://dns.example.com:443/profiles%2Foffice/dns-query",
			wantEscapedPath: "/profiles%2Foffice/dns-query",
		},
		{
			name:            "normal dns-query path",
			input:           "https://1.1.1.1/dns-query",
			wantAddr:        "https://1.1.1.1:443/dns-query",
			wantEscapedPath: "/dns-query",
		},
		{
			name:            "percent-encoded path with query params and proxy fragment",
			input:           "https://dns.example.com:8443/profiles%2Foffice/dns-query?token=abc&region=hk#OfficeProxy&skip-cert-verify=true",
			wantAddr:        "https://dns.example.com:8443/profiles%2Foffice/dns-query?token=abc&region=hk",
			wantEscapedPath: "/profiles%2Foffice/dns-query",
			wantProxy:       "OfficeProxy",
			wantQuery: map[string]string{
				"token":  "abc",
				"region": "hk",
			},
		},
	}

	for _, tc := range testCases {
		t.Run(tc.name, func(t *testing.T) {
			nss, err := defaultParseNameServer([]string{tc.input})
			if err != nil {
				t.Fatalf("defaultParseNameServer(%q): %v", tc.input, err)
			}
			if len(nss) != 1 {
				t.Fatalf("len(nss) = %d, want 1", len(nss))
			}
			ns := nss[0]
			if ns.Addr != tc.wantAddr {
				t.Fatalf("ns.Addr = %q, want %q", ns.Addr, tc.wantAddr)
			}
			if ns.ProxyName != tc.wantProxy {
				t.Fatalf("ns.ProxyName = %q, want %q", ns.ProxyName, tc.wantProxy)
			}

			client := newDoHClient(ns.Addr, nil, false, ns.Params, nil, ns.ProxyName).(*dnsOverHTTPS)
			t.Cleanup(func() {
				_ = client.Close()
			})

			query := &D.Msg{}
			query.SetQuestion("example.com.", D.TypeA)
			reply := &D.Msg{}
			reply.SetReply(query)
			packedReply, err := reply.Pack()
			if err != nil {
				t.Fatalf("reply.Pack: %v", err)
			}

			rt := &captureDoHRoundTripper{respBuf: packedReply}
			httpClient := &http.Client{Transport: rt}

			if _, err := client.exchangeHTTPS(context.Background(), httpClient, query); err != nil {
				t.Fatalf("exchangeHTTPS: %v", err)
			}
			if rt.lastReq == nil {
				t.Fatal("RoundTrip was not called")
			}
			if gotPath := rt.lastReq.URL.EscapedPath(); gotPath != tc.wantEscapedPath {
				t.Fatalf("req.URL.EscapedPath() = %q, want %q", gotPath, tc.wantEscapedPath)
			}
			q := rt.lastReq.URL.Query()
			if q.Get("dns") == "" {
				t.Fatalf("missing dns query parameter in %q", rt.lastReq.URL.RawQuery)
			}
			for k, wantVal := range tc.wantQuery {
				if gotVal := q.Get(k); gotVal != wantVal {
					t.Fatalf("query[%q] = %q, want %q (raw=%q)", k, gotVal, wantVal, rt.lastReq.URL.RawQuery)
				}
			}
		})
	}
}
