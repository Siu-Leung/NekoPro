package libcore

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"math/big"
	"os"
	"path/filepath"
	"testing"
	"time"

	mihomoCA "github.com/metacubex/mihomo/component/ca"
	"github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
)

func TestUpdateRootCACertsAppendsToSystemPoolAndPreservesKeepAlive(t *testing.T) {
	origPool, err := x509.SystemCertPool()
	if err != nil {
		t.Fatalf("x509.SystemCertPool: %v", err)
	}
	t.Cleanup(func() {
		UpdateRootCACerts(nil)
	})

	caKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	caTemplate := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "NekoPro Test Internal CA"},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(time.Hour),
		KeyUsage:              x509.KeyUsageCertSign | x509.KeyUsageCRLSign,
		BasicConstraintsValid: true,
		IsCA:                  true,
	}
	caDER, err := x509.CreateCertificate(rand.Reader, caTemplate, caTemplate, &caKey.PublicKey, caKey)
	if err != nil {
		t.Fatal(err)
	}
	caCert, err := x509.ParseCertificate(caDER)
	if err != nil {
		t.Fatal(err)
	}
	caPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: caDER})

	leafKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	leafTemplate := &x509.Certificate{
		SerialNumber: big.NewInt(2),
		Subject:      pkix.Name{CommonName: "leaf.internal.test"},
		DNSNames:     []string{"leaf.internal.test"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	leafDER, err := x509.CreateCertificate(rand.Reader, leafTemplate, caCert, &leafKey.PublicKey, caKey)
	if err != nil {
		t.Fatal(err)
	}
	leafCert, err := x509.ParseCertificate(leafDER)
	if err != nil {
		t.Fatal(err)
	}

	if !UpdateRootCACerts(caPEM) {
		t.Fatalf("expected UpdateRootCACerts(caPEM) to succeed")
	}

	updatedPool := currentRootCAs()
	if updatedPool == nil {
		t.Fatalf("expected non-nil custom root pool after update")
	}
	if _, err := leafCert.Verify(x509.VerifyOptions{DNSName: "leaf.internal.test", Roots: updatedPool}); err != nil {
		t.Fatalf("expected leaf signed by internal CA to verify against custom root pool, got: %v", err)
	}
	if origPool != nil && updatedPool.Equal(origPool) {
		t.Fatalf("expected updated cert pool to include appended custom CA")
	}

	// KeepAlive httpClient must reuse the shared transport (nil closer) across
	// repeated requests when custom CA generation has not changed.
	hc := NewHttpClient().(*httpClient)
	hc.KeepAlive()
	req1 := hc.NewRequest().(*httpRequest)
	c1, closer1 := req1.prepareH1H2Client()
	if closer1 != nil || c1 != &hc.h1h2Client {
		t.Fatalf("expected first KeepAlive request to reuse h1h2Client with custom CA, closer=%v", closer1)
	}
	req2 := hc.NewRequest().(*httpRequest)
	c2, closer2 := req2.prepareH1H2Client()
	if closer2 != nil || c2 != &hc.h1h2Client {
		t.Fatalf("expected second KeepAlive request to reuse h1h2Client, closer=%v", closer2)
	}

	// CertificateStoreNone must not be overridden by injectCustomRootCA.
	noneOpts := option.Options{
		Certificate: &option.CertificateOptions{Store: constant.CertificateStoreNone},
	}
	injectCustomRootCA(&noneOpts)
	if len(noneOpts.Certificate.Certificate) != 0 {
		t.Fatalf("expected CertificateStoreNone to remain empty, got %d cert(s)", len(noneOpts.Certificate.Certificate))
	}

	// Default options should receive exactly one custom PEM entry.
	sysOpts := option.Options{}
	injectCustomRootCA(&sysOpts)
	if sysOpts.Certificate == nil || len(sysOpts.Certificate.Certificate) != 1 {
		t.Fatalf("expected 1 injected custom CA entry, got %+v", sysOpts.Certificate)
	}

	// Invalid PEM must not clobber the valid custom root pool.
	beforeInvalid := currentRootCAs()
	if UpdateRootCACerts([]byte("not a valid pem")) {
		t.Fatalf("expected invalid PEM to return false")
	}
	if currentRootCAs() != beforeInvalid {
		t.Fatalf("invalid PEM modified custom root pool")
	}

	// Empty PEM must restore unmodified system roots and rotate CA generation so
	// existing httpClient instances pick up the reset pool.
	if !UpdateRootCACerts(nil) {
		t.Fatalf("expected UpdateRootCACerts(nil) to succeed")
	}
	if currentRootCAs() != nil || currentCustomCAPEM() != "" {
		t.Fatalf("expected custom root pool and PEM to be cleared after reset")
	}
	reqAfterReset := hc.NewRequest().(*httpRequest)
	_, closerAfterReset := reqAfterReset.prepareH1H2Client()
	if closerAfterReset == nil {
		t.Fatalf("expected cloned transport after custom CA generation changed")
	}
	_ = closerAfterReset.Close()
}

func TestUpdateRootCACertsSynchronizesMihomoAndComposesWithOutboundCustomCA(t *testing.T) {
	t.Cleanup(func() {
		UpdateRootCACerts(nil)
	})

	makeSelfSigned := func(serial int64, dnsName string) (*x509.Certificate, []byte) {
		key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		tmpl := &x509.Certificate{
			SerialNumber:          big.NewInt(serial),
			Subject:               pkix.Name{CommonName: dnsName},
			DNSNames:              []string{dnsName},
			NotBefore:             time.Now().Add(-time.Hour),
			NotAfter:              time.Now().Add(time.Hour),
			KeyUsage:              x509.KeyUsageCertSign | x509.KeyUsageDigitalSignature,
			ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
			BasicConstraintsValid: true,
			IsCA:                  true,
		}
		der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
		if err != nil {
			t.Fatal(err)
		}
		cert, err := x509.ParseCertificate(der)
		if err != nil {
			t.Fatal(err)
		}
		return cert, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	}

	appCert, appPEM := makeSelfSigned(101, "app-global-ca.internal")
	nodeCert, nodePEM := makeSelfSigned(202, "per-node-ca.internal")

	if !UpdateRootCACerts(appPEM) {
		t.Fatal("UpdateRootCACerts(appPEM) returned false")
	}

	// 1. Default mihomo TLS config trusts appPEM (and does NOT trust nodePEM).
	defaultTLS, err := mihomoCA.GetTLSConfig(mihomoCA.Option{})
	if err != nil {
		t.Fatalf("GetTLSConfig default: %v", err)
	}
	if _, err := appCert.Verify(x509.VerifyOptions{DNSName: "app-global-ca.internal", Roots: defaultTLS.RootCAs}); err != nil {
		t.Fatalf("expected mihomo pool to trust app-imported CA, got %v", err)
	}
	if _, err := nodeCert.Verify(x509.VerifyOptions{DNSName: "per-node-ca.internal", Roots: defaultTLS.RootCAs}); err == nil {
		t.Fatal("default mihomo pool unexpectedly trusted per-node CA")
	}

	// 2. Per-outbound CustomCA composes on top of app-imported CA without mutating default mihomo pool.
	nodeTLS, err := mihomoCA.GetTLSConfig(mihomoCA.Option{CustomCA: string(nodePEM)})
	if err != nil {
		t.Fatalf("GetTLSConfig CustomCA: %v", err)
	}
	if _, err := appCert.Verify(x509.VerifyOptions{DNSName: "app-global-ca.internal", Roots: nodeTLS.RootCAs}); err != nil {
		t.Fatalf("expected nodeTLS to still trust app-imported CA: %v", err)
	}
	if _, err := nodeCert.Verify(x509.VerifyOptions{DNSName: "per-node-ca.internal", Roots: nodeTLS.RootCAs}); err != nil {
		t.Fatalf("expected nodeTLS to trust per-node CustomCA: %v", err)
	}

	// 3. Clearing UpdateRootCACerts(nil) removes appPEM from both libcore and mihomo pools.
	if !UpdateRootCACerts(nil) {
		t.Fatal("UpdateRootCACerts(nil) returned false")
	}
	resetTLS, err := mihomoCA.GetTLSConfig(mihomoCA.Option{})
	if err != nil {
		t.Fatalf("GetTLSConfig after reset: %v", err)
	}
	if _, err := appCert.Verify(x509.VerifyOptions{DNSName: "app-global-ca.internal", Roots: resetTLS.RootCAs}); err == nil {
		t.Fatal("expected mihomo pool to drop app-imported CA after UpdateRootCACerts(nil)")
	}
}

func TestRootsFollowDisk(t *testing.T) {
	old := internalAssetsPath
	internalAssetsPath = t.TempDir()
	defer func() { internalAssetsPath = old; UpdateRootCACerts(nil) }()
	path := filepath.Join(internalAssetsPath, "ca.pem")
	for i := 0; i < 2; i++ {
		cert := x509.Certificate{Subject: pkix.Name{CommonName: "Test root"}, BasicConstraintsValid: true, IsCA: true, NotBefore: time.Now(), NotAfter: time.Now().Add(time.Hour)}
		key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		cert.SerialNumber = big.NewInt(int64(i + 1))
		der, err := x509.CreateCertificate(rand.Reader, &cert, &cert, &key.PublicKey, key)
		if err != nil {
			t.Fatal(err)
		}
		body := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
		if err = os.WriteFile(path+".new", body, 0600); err != nil {
			t.Fatal(err)
		}
		if err = os.Rename(path+".new", path); err != nil {
			t.Fatal(err)
		}
		NewHttpClient()
		if currentCustomCAPEM() != string(body) {
			t.Fatal("certificate not updated")
		}
		gen := currentCustomCAGen()
		NewHttpClient()
		if gen != currentCustomCAGen() {
			t.Fatal("unnecessary pool rebuild")
		}
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	NewHttpClient()
	if currentCustomCAPEM() != "" {
		t.Fatal("deleted certificate retained")
	}
}
