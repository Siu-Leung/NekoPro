package transport

import (
	"context"
	"net/url"
	"testing"

	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
)

func TestApplyDNSQueryPathAndNewHTTPS(t *testing.T) {
	cases := []struct {
		name     string
		pathOpt  string
		wantPath string
		wantRawQ string
		wantURL  string
	}{
		{
			name:     "empty defaults to /dns-query",
			pathOpt:  "",
			wantPath: "/dns-query",
			wantRawQ: "",
			wantURL:  "https://1.1.1.1/dns-query",
		},
		{
			name:     "explicit root slash preserved",
			pathOpt:  "/",
			wantPath: "/",
			wantRawQ: "",
			wantURL:  "https://1.1.1.1/",
		},
		{
			name:     "path with query token splits cleanly without %3F",
			pathOpt:  "/dns-query?token=xyz&ecs=1",
			wantPath: "/dns-query",
			wantRawQ: "token=xyz&ecs=1",
			wantURL:  "https://1.1.1.1/dns-query?token=xyz&ecs=1",
		},
		{
			name:     "root path with query splits cleanly",
			pathOpt:  "/?dns=AAABAAAB",
			wantPath: "/",
			wantRawQ: "dns=AAABAAAB",
			wantURL:  "https://1.1.1.1/?dns=AAABAAAB",
		},
		{
			name:     "query-only defaults path to /dns-query",
			pathOpt:  "?token=abc",
			wantPath: "/dns-query",
			wantRawQ: "token=abc",
			wantURL:  "https://1.1.1.1/dns-query?token=abc",
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			u := url.URL{Scheme: "https", Host: "1.1.1.1"}
			if err := ApplyDNSQueryPath(&u, tc.pathOpt); err != nil {
				t.Fatalf("ApplyDNSQueryPath(%q) failed: %v", tc.pathOpt, err)
			}
			if u.Path != tc.wantPath || u.RawQuery != tc.wantRawQ || u.String() != tc.wantURL {
				t.Fatalf("ApplyDNSQueryPath(%q) => Path=%q RawQuery=%q URL=%q, want Path=%q RawQuery=%q URL=%q",
					tc.pathOpt, u.Path, u.RawQuery, u.String(), tc.wantPath, tc.wantRawQ, tc.wantURL)
			}

			var opts option.RemoteHTTPSDNSServerOptions
			opts.Server = "1.1.1.1"
			opts.Path = tc.pathOpt
			tr, err := NewHTTPS(context.Background(), log.NewNOPFactory().Logger(), "dns-https", opts)
			if err != nil {
				t.Fatalf("NewHTTPS(%q) failed: %v", tc.pathOpt, err)
			}
			httpsTr := tr.(*HTTPSTransport)
			if got := httpsTr.destination.String(); got != tc.wantURL {
				t.Fatalf("NewHTTPS(%q) destination = %q, want %q", tc.pathOpt, got, tc.wantURL)
			}
		})
	}
}
