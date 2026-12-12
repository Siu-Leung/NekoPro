package vless_xhttp

import (
	"testing"
)

func TestParseFingerprintStrictRejectsInvalidInputs(t *testing.T) {
	if fp, ufp, err := parseFingerprintStrict("not-a-valid-fingerprint", ""); err == nil {
		t.Fatalf("expected error for invalid fingerprint, got fp=%q ufp=%q", fp, ufp)
	}
	if fp, ufp, err := parseFingerprintStrict("sha256:short", ""); err == nil {
		t.Fatalf("expected error for malformed sha256 pin, got fp=%q ufp=%q", fp, ufp)
	}
	// Valid uTLS preset should succeed
	fp, ufp, err := parseFingerprintStrict("chrome", "")
	if err != nil || fp != "" || ufp != "chrome" {
		t.Fatalf("expected uTLS chrome, got fp=%q ufp=%q err=%v", fp, ufp, err)
	}
	// Valid 64-hex SHA-256 pin should succeed
	validHex := "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
	fp, ufp, err = parseFingerprintStrict(validHex, "")
	if err != nil || fp != validHex || ufp != "" {
		t.Fatalf("expected valid cert pin, got fp=%q ufp=%q err=%v", fp, ufp, err)
	}
}
