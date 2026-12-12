package ca

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"math/big"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

func generateTestCAPEM(t *testing.T, commonName string) (*x509.Certificate, *ecdsa.PrivateKey, string, string) {
	t.Helper()
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	require.NoError(t, err)
	tmpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: commonName},
		DNSNames:              []string{commonName},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(24 * time.Hour),
		KeyUsage:              x509.KeyUsageCertSign | x509.KeyUsageDigitalSignature,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth, x509.ExtKeyUsageClientAuth},
		BasicConstraintsValid: true,
		IsCA:                  true,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &priv.PublicKey, priv)
	require.NoError(t, err)
	parsed, err := x509.ParseCertificate(der)
	require.NoError(t, err)
	certPEM := string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}))
	keyDER, err := x509.MarshalECPrivateKey(priv)
	require.NoError(t, err)
	keyPEM := string(pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER}))
	return parsed, priv, certPEM, keyPEM
}

func TestGetTLSConfigCustomCAVsMTLS(t *testing.T) {
	caCert, _, caPEM, keyPEM := generateTestCAPEM(t, "custom-server.example")

	// 1. CustomCA without PrivateKey succeeds and trusts caCert without mutating globalCertPool.
	cfg, err := GetTLSConfig(Option{
		CustomCA: caPEM,
	})
	require.NoError(t, err)
	require.NotNil(t, cfg.RootCAs)
	require.Nil(t, cfg.GetClientCertificate)

	_, err = caCert.Verify(x509.VerifyOptions{
		DNSName: "custom-server.example",
		Roots:   cfg.RootCAs,
	})
	require.NoError(t, err)

	// Global pool must NOT trust the ephemeral per-outbound caCert.
	_, err = caCert.Verify(x509.VerifyOptions{
		DNSName: "custom-server.example",
		Roots:   GetCertPool(),
	})
	require.Error(t, err)

	// 2. Invalid CustomCA PEM fails with clear error.
	_, err = GetTLSConfig(Option{
		CustomCA: "not-a-valid-pem",
	})
	require.ErrorContains(t, err, "failed to parse custom CA certificate PEM")

	// 3. mTLS Certificate without PrivateKey still fails, while Certificate + PrivateKey succeeds.
	_, err = GetTLSConfig(Option{
		Certificate: caPEM,
	})
	require.Error(t, err)

	mtlsCfg, err := GetTLSConfig(Option{
		Certificate: caPEM,
		PrivateKey:  keyPEM,
	})
	require.NoError(t, err)
	require.NotNil(t, mtlsCfg.GetClientCertificate)
}

func TestGetTLSConfigCustomCAOnlyIsolatesFromGlobalPool(t *testing.T) {
	ca1, _, ca1PEM, _ := generateTestCAPEM(t, "pinned-ca.example")
	ca2, _, _, _ := generateTestCAPEM(t, "other-ca.example")

	cfg, err := GetTLSConfig(Option{
		CustomCA:     ca1PEM,
		CustomCAOnly: true,
	})
	require.NoError(t, err)
	require.NotNil(t, cfg.RootCAs)

	// Must trust the configured custom CA.
	_, err = ca1.Verify(x509.VerifyOptions{
		DNSName: "pinned-ca.example",
		Roots:   cfg.RootCAs,
	})
	require.NoError(t, err)

	// Must NOT trust unrelated CAs or global system roots.
	_, err = ca2.Verify(x509.VerifyOptions{
		DNSName: "other-ca.example",
		Roots:   cfg.RootCAs,
	})
	require.Error(t, err)
	require.False(t, cfg.RootCAs.Equal(GetCertPool()))
}
