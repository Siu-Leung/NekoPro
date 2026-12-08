package vless_xhttp

import (
	"testing"

	"github.com/metacubex/mihomo/adapter/outbound"
	"github.com/metacubex/mihomo/transport/vless/encryption"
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
