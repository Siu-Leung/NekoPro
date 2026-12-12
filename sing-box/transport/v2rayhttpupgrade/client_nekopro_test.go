package v2rayhttpupgrade

import (
	"context"
	"testing"

	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/json/badoption"
	M "github.com/sagernet/sing/common/metadata"
)

func TestHTTPUpgradeDefaultBrowserUAAndDefaultPortOmission(t *testing.T) {
	client, err := NewClient(
		context.Background(),
		nil,
		M.ParseSocksaddrHostPort("cos-cdn-u.alicdn.win", 80),
		option.V2RayHTTPUpgradeOptions{
			Path: "/ws?ed=2048",
			Headers: badoption.HTTPHeader{
				"x-custom": {"ok"},
			},
		},
		nil,
	)
	if err != nil {
		t.Fatalf("NewClient failed: %v", err)
	}
	if client.host != "cos-cdn-u.alicdn.win" {
		t.Fatalf("expected default port 80 omitted in Host, got %q", client.host)
	}
	if ua := client.headers.Get("User-Agent"); ua != defaultHTTPUpgradeUserAgent {
		t.Fatalf("expected browser User-Agent, got %q", ua)
	}
	if got := client.headers.Get("X-Custom"); got != "ok" {
		t.Fatalf("expected canonicalized custom header, got %q", got)
	}
	if client.requestURL.Path != "/ws" || client.requestURL.RawQuery != "ed=2048" {
		t.Fatalf("unexpected requestURL: %s", client.requestURL.String())
	}

	// Lowercase user-agent in options must be honored without being overwritten.
	customClient, err := NewClient(
		context.Background(),
		nil,
		M.ParseSocksaddrHostPort("cos-cdn-u.alicdn.win", 8080),
		option.V2RayHTTPUpgradeOptions{
			Headers: badoption.HTTPHeader{
				"user-agent": {"MyCustomUA/2.0"},
			},
		},
		nil,
	)
	if err != nil {
		t.Fatalf("NewClient custom UA failed: %v", err)
	}
	if customClient.host != "cos-cdn-u.alicdn.win:8080" {
		t.Fatalf("expected non-default port retained in Host, got %q", customClient.host)
	}
	if ua := customClient.headers.Get("User-Agent"); ua != "MyCustomUA/2.0" {
		t.Fatalf("expected custom User-Agent preserved, got %q", ua)
	}
}
