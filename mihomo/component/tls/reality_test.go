package tls

import (
	"crypto/ed25519"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha512"
	"crypto/x509"
	"strings"
	"testing"

	utls "github.com/metacubex/utls"
)

func TestRealityVerifierEmptyPeerCertificatesNoPanic(t *testing.T) {
	verifier := &realityVerifier{
		serverName: "example.com",
		authKey:    make([]byte, 32),
	}

	err := verifier.VerifyConnection(utls.ConnectionState{
		PeerCertificates: nil,
	})
	if err == nil {
		t.Fatal("expected error when peer presents no certificates")
	}
	if !strings.Contains(err.Error(), "no certificates") {
		t.Fatalf("unexpected error: %v", err)
	}
	if verifier.verified {
		t.Fatal("expected verifier.verified to remain false")
	}
}

func TestRealityVerifierValidEd25519HMAC(t *testing.T) {
	pub, _, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	authKey := []byte("0123456789abcdef0123456789abcdef")
	h := hmac.New(sha512.New, authKey)
	h.Write(pub)
	sig := h.Sum(nil)

	verifier := &realityVerifier{
		serverName: "example.com",
		authKey:    authKey,
	}
	cert := &x509.Certificate{
		PublicKey: pub,
		Signature: sig,
	}
	if err := verifier.VerifyConnection(utls.ConnectionState{
		PeerCertificates: []*x509.Certificate{cert},
	}); err != nil {
		t.Fatalf("VerifyConnection failed for valid REALITY signature: %v", err)
	}
	if !verifier.verified {
		t.Fatal("expected verifier.verified to be true")
	}
}

func TestRealityVerifierInvalidSignatureRejectsUntrustedCert(t *testing.T) {
	pub, _, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	verifier := &realityVerifier{
		serverName: "example.com",
		authKey:    []byte("0123456789abcdef0123456789abcdef"),
	}
	cert := &x509.Certificate{
		PublicKey: pub,
		Signature: make([]byte, 64),
	}
	if err := verifier.VerifyConnection(utls.ConnectionState{
		PeerCertificates: []*x509.Certificate{cert},
	}); err == nil {
		t.Fatal("expected invalid REALITY signature with untrusted cert to fail")
	}
	if verifier.verified {
		t.Fatal("expected verifier.verified to remain false")
	}
}
