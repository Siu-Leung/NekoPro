package outbound

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/pem"
	"math/big"
	"testing"
	"time"
)

func boolPtr(v bool) *bool       { return &v }
func stringPtr(v string) *string { return &v }

func TestVlessXHTTPDownloadSettingsCannotDowngradeSecurity(t *testing.T) {
	caKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	caDER, err := x509.CreateCertificate(rand.Reader, &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "Test CA"},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(time.Hour),
		IsCA:                  true,
		BasicConstraintsValid: true,
	}, &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "Test CA"},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(time.Hour),
		IsCA:                  true,
		BasicConstraintsValid: true,
	}, &caKey.PublicKey, caKey)
	if err != nil {
		t.Fatal(err)
	}
	caPEM := string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: caDER}))
	realityPub := base64.RawURLEncoding.EncodeToString(make([]byte, 32))

	baseOpt := func(ds *XHTTPDownloadSettings) VlessOption {
		return VlessOption{
			Name:    "vless-xhttp-test",
			Server:  "example.com",
			Port:    443,
			UUID:    "11111111-1111-1111-1111-111111111111",
			Network: "xhttp",
			TLS:     true,
			XHTTPOpts: XHTTPOptions{
				Mode:             "packet-up",
				Path:             "/xhttp",
				DownloadSettings: ds,
			},
		}
	}

	cases := []struct {
		name    string
		opt     VlessOption
		wantErr bool
	}{
		{
			name:    "download_disables_tls_under_main_tls",
			opt:     baseOpt(&XHTTPDownloadSettings{TLS: boolPtr(false)}),
			wantErr: true,
		},
		{
			name:    "download_enables_skip_cert_verify_under_verified_main",
			opt:     baseOpt(&XHTTPDownloadSettings{SkipCertVerify: boolPtr(true)}),
			wantErr: true,
		},
		{
			name: "download_reality_with_fingerprint",
			opt: baseOpt(&XHTTPDownloadSettings{
				Fingerprint: stringPtr("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"),
				RealityOpts: &RealityOptions{PublicKey: realityPub},
			}),
			wantErr: true,
		},
		{
			name: "download_reality_with_custom_ca",
			opt: baseOpt(&XHTTPDownloadSettings{
				CustomCA:    stringPtr(caPEM),
				RealityOpts: &RealityOptions{PublicKey: realityPub},
			}),
			wantErr: true,
		},
		{
			name: "download_preserves_tls_and_cert_verification",
			opt: baseOpt(&XHTTPDownloadSettings{
				Server: stringPtr("dl.example.com"),
				TLS:    boolPtr(true),
			}),
			wantErr: false,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			p, err := NewVless(tc.opt)
			if p != nil {
				_ = p.Close()
			}
			if (err != nil) != tc.wantErr {
				t.Fatalf("NewVless() err = %v, wantErr = %v", err, tc.wantErr)
			}
		})
	}
}
