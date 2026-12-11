package wireguard

import (
	"strings"
	"testing"
)

func TestRedactWireGuardIpcConfStripsPrivateAndPresharedKeys(t *testing.T) {
	const (
		privateKeyHex   = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
		presharedKeyHex = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
		publicKeyHex    = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
	)

	raw := strings.Join([]string{
		"private_key=" + privateKeyHex,
		"listen_port=51820",
		"public_key=" + publicKeyHex,
		"endpoint=198.51.100.10:51820",
		"preshared_key=" + presharedKeyHex,
		"allowed_ip=0.0.0.0/0",
	}, "\n")

	redacted := redactWireGuardIpcConf(raw)

	if strings.Contains(redacted, privateKeyHex) {
		t.Fatalf("redacted IPC config still contains private_key: %s", redacted)
	}
	if strings.Contains(redacted, presharedKeyHex) {
		t.Fatalf("redacted IPC config still contains preshared_key: %s", redacted)
	}
	if !strings.Contains(redacted, "private_key=[REDACTED]") {
		t.Fatalf("expected private_key=[REDACTED], got: %s", redacted)
	}
	if !strings.Contains(redacted, "preshared_key=[REDACTED]") {
		t.Fatalf("expected preshared_key=[REDACTED], got: %s", redacted)
	}
	if !strings.Contains(redacted, "public_key="+publicKeyHex) || !strings.Contains(redacted, "endpoint=198.51.100.10:51820") {
		t.Fatalf("expected non-secret peer fields preserved, got: %s", redacted)
	}
}
