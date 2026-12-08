package quic

import (
	"context"
	"testing"

	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
)

func TestNewHTTP3PathQuerySupport(t *testing.T) {
	cases := []struct {
		pathOpt string
		wantURL string
	}{
		{"", "https://1.1.1.1/dns-query"},
		{"/", "https://1.1.1.1/"},
		{"/dns-query?token=xyz", "https://1.1.1.1/dns-query?token=xyz"},
		{"/?dns=AAABAAAB", "https://1.1.1.1/?dns=AAABAAAB"},
	}
	for _, tc := range cases {
		var opts option.RemoteHTTPSDNSServerOptions
		opts.Server = "1.1.1.1"
		opts.Path = tc.pathOpt
		tr, err := NewHTTP3(context.Background(), log.NewNOPFactory().Logger(), "dns-h3", opts)
		if err != nil {
			t.Fatalf("NewHTTP3(%q) failed: %v", tc.pathOpt, err)
		}
		h3Tr := tr.(*HTTP3Transport)
		if got := h3Tr.destination.String(); got != tc.wantURL {
			t.Fatalf("NewHTTP3(%q) destination = %q, want %q", tc.pathOpt, got, tc.wantURL)
		}
	}
}
