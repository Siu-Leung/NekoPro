package outbound

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/pem"
	"math/big"
	"net"
	"strings"
	"testing"
	"time"

	"github.com/metacubex/tls"
)

func generateSelfSignedCertPEM(t *testing.T, dnsName string) (certPEM string, tlsCert tls.Certificate) {
	t.Helper()
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber:          big.NewInt(42),
		Subject:               pkix.Name{CommonName: dnsName},
		DNSNames:              []string{dnsName},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(24 * time.Hour),
		KeyUsage:              x509.KeyUsageCertSign | x509.KeyUsageDigitalSignature,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		BasicConstraintsValid: true,
		IsCA:                  true,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &priv.PublicKey, priv)
	if err != nil {
		t.Fatal(err)
	}
	certBytes := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyDER, err := x509.MarshalECPrivateKey(priv)
	if err != nil {
		t.Fatal(err)
	}
	keyBytes := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	pair, err := tls.X509KeyPair(certBytes, keyBytes)
	if err != nil {
		t.Fatal(err)
	}
	return string(certBytes), pair
}

func TestECHOptionsParseSupportsPEMAndRawBase64(t *testing.T) {
	want := []byte{0x00, 0x22, 0xfe, 0x0d, 0x00, 0x1e, 0x01, 0x02, 0x03, 0x04}
	rawB64 := base64.StdEncoding.EncodeToString(want)
	pemWrapped := string(pem.EncodeToMemory(&pem.Block{Type: "ECH CONFIGS", Bytes: want}))
	singleLinePEM := "-----BEGIN ECH CONFIGS----- " + rawB64 + " -----END ECH CONFIGS-----"
	multilineB64 := "  " + rawB64[:6] + "\r\n  " + rawB64[6:] + "\n"

	for name, cfgStr := range map[string]string{
		"pem_block":       pemWrapped,
		"single_line_pem": singleLinePEM,
		"raw_base64":      rawB64,
		"multiline_b64":   multilineB64,
	} {
		t.Run(name, func(t *testing.T) {
			parsed, err := (ECHOptions{Enable: true, Config: cfgStr}).Parse()
			if err != nil || parsed == nil {
				t.Fatalf("Parse(%s) = (%v, %v), want valid config", name, parsed, err)
			}
			got, err := parsed.GetEncryptedClientHelloConfigList(context.Background(), "ech.example")
			if err != nil || !bytes.Equal(got, want) {
				t.Fatalf("GetEncryptedClientHelloConfigList = (%x, %v), want %x", got, err, want)
			}
		})
	}

	wrongPEM := string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: want}))
	for name, bad := range map[string]string{
		"wrong_pem_type": wrongPEM,
		"corrupt_base64": "%%%not-base64%%%",
	} {
		t.Run(name, func(t *testing.T) {
			if _, err := (ECHOptions{Enable: true, Config: bad}).Parse(); err == nil {
				t.Fatalf("expected error for %s", name)
			}
		})
	}
}

func TestVlessCustomCATrustsSelfSignedServerAndFailsFastOnInvalidPEM(t *testing.T) {
	if _, err := NewVless(VlessOption{
		Name:       "bad-ca",
		Server:     "127.0.0.1",
		Port:       443,
		UUID:       "00000000-0000-4000-8000-000000000001",
		TLS:        true,
		ServerName: "selfsigned.vless.internal",
		CustomCA:   "invalid-pem-payload",
	}); err == nil || !strings.Contains(err.Error(), "failed to parse custom CA certificate PEM") {
		t.Fatalf("expected invalid CustomCA error, got %v", err)
	}

	certPEM, serverCert := generateSelfSignedCertPEM(t, "selfsigned.vless.internal")
	v, err := NewVless(VlessOption{
		Name:       "valid-ca",
		Server:     "127.0.0.1",
		Port:       443,
		UUID:       "00000000-0000-4000-8000-000000000001",
		TLS:        true,
		Network:    "tcp",
		ServerName: "selfsigned.vless.internal",
		CustomCA:   certPEM,
	})
	if err != nil {
		t.Fatalf("NewVless with CustomCA failed: %v", err)
	}
	defer v.Close()

	clientSide, serverSide := net.Pipe()
	defer clientSide.Close()
	defer serverSide.Close()

	serverErrCh := make(chan error, 1)
	go func() {
		srv := tls.Server(serverSide, &tls.Config{Certificates: []tls.Certificate{serverCert}})
		serverErrCh <- srv.Handshake()
	}()

	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	tlsConn, err := v.streamTLSConn(ctx, clientSide, false)
	if err != nil {
		t.Fatalf("streamTLSConn with CustomCA failed: %v", err)
	}
	_ = tlsConn.Close()
	if srvErr := <-serverErrCh; srvErr != nil {
		t.Fatalf("server TLS handshake failed: %v", srvErr)
	}
}

func TestNewMasqueCleansUpResourcesWhenDNSParseFails(t *testing.T) {
	privB64, pubB64 := generateMasqueKeyPairB64(t)

	for _, netMode := range []string{"", "h2", "h3-l4proxy"} {
		_, err := NewMasque(MasqueOption{
			Name:             "bad-dns-" + netMode,
			Server:           "162.159.198.1",
			Port:             443,
			PrivateKey:       privB64,
			PublicKey:        pubB64,
			Ip:               "172.16.0.2/32",
			Network:          netMode,
			RemoteDnsResolve: true,
			Dns:              []string{"://invalid-dns-scheme"},
		})
		if err == nil {
			t.Fatalf("expected NewMasque(network=%q) to fail on malformed DNS server", netMode)
		}
	}
}
