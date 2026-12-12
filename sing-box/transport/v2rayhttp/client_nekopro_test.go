package v2rayhttp

import (
	"context"
	"testing"

	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
)

func TestV2RayHTTPDefaultBrowserUAAndH2AuthorityFallback(t *testing.T) {
	tr, err := NewClient(
		context.Background(),
		nil,
		M.ParseSocksaddrHostPort("edge.cdn.example", 443),
		option.V2RayHTTPOptions{
			Path: "/h2?token=1",
		},
		nil,
	)
	if err != nil {
		t.Fatalf("NewClient failed: %v", err)
	}
	c := tr.(*Client)
	if ua := c.headers.Get("User-Agent"); ua != defaultV2RayHTTPUserAgent {
		t.Fatalf("expected browser User-Agent, got %q", ua)
	}
	if got := c.defaultHTTP2Authority(); got != "edge.cdn.example" {
		t.Fatalf("expected serverAddr fallback instead of www.example.com, got %q", got)
	}
	c.tlsServerName = "origin.cdn.example"
	if got := c.defaultHTTP2Authority(); got != "origin.cdn.example" {
		t.Fatalf("expected tlsServerName fallback, got %q", got)
	}
}
