package vless_xhttp

import (
	"context"
	"strings"
	"testing"

	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
)

func TestNewOutboundRejectsXHTTPWithVisionWithoutVLESSEncryption(t *testing.T) {
	baseOpts := option.VlessXHTTPOutboundOptions{
		ServerOptions: option.ServerOptions{
			Server:     "127.0.0.1",
			ServerPort: 443,
		},
		UUID:      "00000000-0000-0000-0000-000000000001",
		Network:   "xhttp",
		TLS:       true,
		XHTTPPath: "/xhttp",
	}

	withVision := baseOpts
	withVision.Flow = "xtls-rprx-vision"
	out, err := NewOutbound(context.Background(), nil, log.NewNOPFactory().Logger(), "test-xhttp-vision", withVision)
	if err == nil {
		if closer, ok := out.(interface{ Close() error }); ok {
			_ = closer.Close()
		}
		t.Fatal("expected NewOutbound to reject xhttp + xtls-rprx-vision without VLESS encryption")
	}
	if !strings.Contains(err.Error(), "not supported on xhttp without VLESS encryption") {
		t.Fatalf("unexpected error: %v", err)
	}

	withoutVision := baseOpts
	out, err = NewOutbound(context.Background(), nil, log.NewNOPFactory().Logger(), "test-xhttp-no-vision", withoutVision)
	if err != nil {
		t.Fatalf("expected NewOutbound to accept xhttp without vision, got: %v", err)
	}
	if closer, ok := out.(interface{ Close() error }); ok {
		_ = closer.Close()
	}
}
