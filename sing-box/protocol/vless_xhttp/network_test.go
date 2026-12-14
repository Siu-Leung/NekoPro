package vless_xhttp

import (
	"context"
	"testing"

	"github.com/metacubex/mihomo/adapter/outbound"
	"github.com/metacubex/mihomo/transport/vless/encryption"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/service"
)

func TestResolveNetwork(t *testing.T) {
	for input, want := range map[string]string{
		"":          "xhttp",
		"xhttp":     "xhttp",
		"SplitHTTP": "xhttp",
		"tcp":       "tcp",
		" raw ":     "tcp",
	} {
		got, err := resolveNetwork(input)
		if err != nil || got != want {
			t.Fatalf("resolveNetwork(%q) = (%q, %v), want %q", input, got, err, want)
		}
	}
	for _, input := range []string{"ws", "grpc", "httpupgrade"} {
		if _, err := resolveNetwork(input); err == nil {
			t.Fatalf("resolveNetwork(%q) should reject transports the bridge does not configure", input)
		}
	}
}

// The bridge passes the profile string straight to Mihomo; make sure the client
// strings produced by Xray/Mihomo share links are accepted and garbage is not.
func TestEncryptionClientStrings(t *testing.T) {
	for _, value := range []string{"", "none"} {
		if client, err := encryption.NewClient(value); err != nil || client != nil {
			t.Fatalf("NewClient(%q) = (%v, %v), want disabled", value, client, err)
		}
	}
	if _, err := encryption.NewClient("mlkem768x25519plus.native.0rtt"); err == nil {
		t.Fatal("NewClient should reject an encryption string without keys")
	}
}

func TestApplyXHTTPExtraNoGRPCHeader(t *testing.T) {
	for _, payload := range []string{
		`{"noGRPCHeader":true}`,
		`{"noGrpcHeader":true}`,
		`{"no-grpc-header":true}`,
	} {
		var opts outbound.XHTTPOptions
		if err := applyXHTTPExtra(&opts, payload); err != nil {
			t.Fatalf("applyXHTTPExtra(%s) returned error: %v", payload, err)
		}
		if !opts.NoGRPCHeader {
			t.Fatalf("applyXHTTPExtra(%s) did not set NoGRPCHeader", payload)
		}
	}
}

func TestPacketEncodingNoneVsUnspecifiedDefault(t *testing.T) {
	ctx := service.ContextWithDefaultRegistry(context.Background())
	service.MustRegister[adapter.DNSRouter](ctx, &stubDNSRouter{})
	service.MustRegister[adapter.DNSTransportManager](ctx, &stubTransportMgr{})
	logger := log.NewNOPFactory().Logger()

	cases := []struct {
		packetEncoding string
		wantXUDP       bool
	}{
		{packetEncoding: "", wantXUDP: true},
		{packetEncoding: "xudp", wantXUDP: true},
		{packetEncoding: "packetaddr", wantXUDP: false},
		{packetEncoding: "none", wantXUDP: false},
	}

	for _, tc := range cases {
		outAdapter, err := NewOutbound(ctx, nil, logger, "vless-pe", option.VlessXHTTPOutboundOptions{
			ServerOptions:  option.ServerOptions{Server: "198.51.100.10", ServerPort: 443},
			UUID:           "00000000-0000-4000-8000-000000000001",
			UDP:            true,
			TLS:            true,
			PacketEncoding: tc.packetEncoding,
		})
		if err != nil {
			t.Fatalf("NewOutbound(packet_encoding=%q) failed: %v", tc.packetEncoding, err)
		}
		out := outAdapter.(*Outbound)
		lease, err := out.pool.Acquire(context.Background())
		if err != nil {
			t.Fatal(err)
		}
		lease.Release()
		if got := lease.Proxy().ProxyInfo().XUDP; got != tc.wantXUDP {
			_ = out.Close()
			t.Fatalf("packet_encoding=%q: ProxyInfo().XUDP = %v, want %v", tc.packetEncoding, got, tc.wantXUDP)
		}

		old, err := out.pool.Acquire(ctx)
		if err != nil {
			t.Fatal(err)
		}
		out.InterfaceUpdated(ctx)
		fresh, err := out.pool.Acquire(ctx)
		if err != nil {
			t.Fatal(err)
		}
		if old.Proxy() == fresh.Proxy() || old.Finish(nil, nil, false) == nil || fresh.Finish(nil, nil, false) != nil {
			t.Fatal("interface change did not isolate the old client")
		}
		old.Release()
		fresh.Release()
		_ = out.Close()
	}
}
