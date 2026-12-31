package vless_xhttp

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/pem"
	"math/big"
	"strings"
	"testing"
	"time"

	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
)

func testSelfSignedCAPEM(t *testing.T) string {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "test-ca"},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(time.Hour),
		IsCA:                  true,
		BasicConstraintsValid: true,
		KeyUsage:              x509.KeyUsageCertSign,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	return string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}))
}

func TestDownloadSettingsSecurityInvariants(t *testing.T) {
	validPubKey := base64.RawURLEncoding.EncodeToString(make([]byte, 32))
	validPin := strings.Repeat("a", 64)
	validCA := testSelfSignedCAPEM(t)

	tests := []struct {
		name      string
		mutate    func(*option.VlessXHTTPOutboundOptions)
		wantErr   string
	}{
		{
			name: "rejects downloadSettings tls=false when main uses TLS",
			mutate: func(o *option.VlessXHTTPOutboundOptions) {
				o.TLS = true
				o.XHTTPExtra = `{"downloadSettings":{"server":"dl.example","port":80,"tls":false}}`
			},
			wantErr: "cannot disable TLS",
		},
		{
			name: "rejects downloadSettings security=none when main uses REALITY",
			mutate: func(o *option.VlessXHTTPOutboundOptions) {
				o.RealityPublicKey = validPubKey
				o.XHTTPExtra = `{"downloadSettings":{"server":"dl.example","port":80,"security":"none"}}`
			},
			wantErr: "cannot disable TLS",
		},
		{
			name: "rejects downloadSettings skipCertVerify=true when main verifies certs",
			mutate: func(o *option.VlessXHTTPOutboundOptions) {
				o.TLS = true
				o.SkipCertVerify = false
				o.XHTTPExtra = `{"downloadSettings":{"server":"dl.example","port":443,"tls":true,"skipCertVerify":true}}`
			},
			wantErr: "cannot enable skipCertVerify",
		},
		{
			name: "rejects downloadSettings REALITY combined with cert fingerprint",
			mutate: func(o *option.VlessXHTTPOutboundOptions) {
				o.TLS = true
				o.XHTTPExtra = `{"downloadSettings":{"server":"dl.example","port":443,"fingerprint":"` + validPin + `","realityOpts":{"publicKey":"` + validPubKey + `"}}}`
			},
			wantErr: "certificate fingerprint cannot be combined with REALITY",
		},
		{
			name: "rejects downloadSettings REALITY combined with main custom CA",
			mutate: func(o *option.VlessXHTTPOutboundOptions) {
				o.TLS = true
				o.Certificate = validCA
				o.XHTTPExtra = `{"downloadSettings":{"server":"dl.example","port":443,"realityOpts":{"publicKey":"` + validPubKey + `"}}}`
			},
			wantErr: "custom CA",
		},
		{
			name: "rejects downloadSettings REALITY combined with skipCertVerify",
			mutate: func(o *option.VlessXHTTPOutboundOptions) {
				o.TLS = true
				o.SkipCertVerify = true
				o.XHTTPExtra = `{"downloadSettings":{"server":"dl.example","port":443,"skipCertVerify":true,"realityOpts":{"publicKey":"` + validPubKey + `"}}}`
			},
			wantErr: "skipCertVerify cannot be combined with REALITY",
		},
		{
			name: "allows verified TLS downloadSettings under verified TLS main",
			mutate: func(o *option.VlessXHTTPOutboundOptions) {
				o.TLS = true
				o.XHTTPExtra = `{"downloadSettings":{"server":"dl.example","port":443,"tls":true,"servername":"dl.example"}}`
			},
		},
		{
			name: "allows plaintext downloadSettings when main itself is plaintext",
			mutate: func(o *option.VlessXHTTPOutboundOptions) {
				o.TLS = false
				o.XHTTPExtra = `{"downloadSettings":{"server":"dl.example","port":80,"tls":false}}`
			},
		},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			opts := option.VlessXHTTPOutboundOptions{
				ServerOptions: option.ServerOptions{
					Server:     "1.1.1.1",
					ServerPort: 443,
				},
				UUID:       "11111111-1111-4111-8111-111111111111",
				Network:    "xhttp",
				ServerName: "example.com",
				XHTTPPath:  "/xhttp",
			}
			tt.mutate(&opts)
			_, err := NewOutbound(context.Background(), nil, log.NewNOPFactory().Logger(), "vless-test", opts)
			if tt.wantErr == "" {
				if err != nil {
					t.Fatalf("unexpected error: %v", err)
				}
				return
			}
			if err == nil {
				t.Fatalf("expected error containing %q, got nil", tt.wantErr)
			}
			if !strings.Contains(err.Error(), tt.wantErr) {
				t.Fatalf("error = %q, want substring %q", err.Error(), tt.wantErr)
			}
		})
	}
}
