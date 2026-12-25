package ca

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"math/big"
	"net"
	"testing"
	"time"

	"github.com/metacubex/tls"
	"github.com/stretchr/testify/require"
)

type pinnedChain struct {
	rootDER, interDER, leafDER []byte
	leafKey                    *ecdsa.PrivateKey
}

func newPinnedChain(t *testing.T, dnsNames []string, ips []net.IP) pinnedChain {
	t.Helper()
	now := time.Now()
	rootKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	require.NoError(t, err)
	rootTmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "pin root"},
		NotBefore: now.Add(-time.Hour), NotAfter: now.Add(time.Hour),
		KeyUsage: x509.KeyUsageCertSign, BasicConstraintsValid: true, IsCA: true,
	}
	rootDER, err := x509.CreateCertificate(rand.Reader, rootTmpl, rootTmpl, &rootKey.PublicKey, rootKey)
	require.NoError(t, err)
	rootCert, err := x509.ParseCertificate(rootDER)
	require.NoError(t, err)

	interKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	require.NoError(t, err)
	interTmpl := &x509.Certificate{
		SerialNumber: big.NewInt(2), Subject: pkix.Name{CommonName: "pin intermediate"},
		NotBefore: now.Add(-time.Hour), NotAfter: now.Add(time.Hour),
		KeyUsage: x509.KeyUsageCertSign, BasicConstraintsValid: true, IsCA: true,
	}
	interDER, err := x509.CreateCertificate(rand.Reader, interTmpl, rootCert, &interKey.PublicKey, rootKey)
	require.NoError(t, err)
	interCert, err := x509.ParseCertificate(interDER)
	require.NoError(t, err)

	leafKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	require.NoError(t, err)
	leafTmpl := &x509.Certificate{
		SerialNumber: big.NewInt(3), Subject: pkix.Name{CommonName: "pin leaf"},
		DNSNames: dnsNames, IPAddresses: ips,
		NotBefore: now.Add(-time.Hour), NotAfter: now.Add(time.Hour),
		KeyUsage:    x509.KeyUsageDigitalSignature,
		ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	leafDER, err := x509.CreateCertificate(rand.Reader, leafTmpl, interCert, &leafKey.PublicKey, interKey)
	require.NoError(t, err)
	return pinnedChain{rootDER: rootDER, interDER: interDER, leafDER: leafDER, leafKey: leafKey}
}

func handshakeWithPin(t *testing.T, network, listenAddr string, chain pinnedChain, pin, serverName string) error {
	t.Helper()
	ln, err := tls.Listen(network, listenAddr, &tls.Config{
		Certificates: []tls.Certificate{{
			Certificate: [][]byte{chain.leafDER, chain.interDER, chain.rootDER},
			PrivateKey:  chain.leafKey,
		}},
	})
	if err != nil {
		t.Skipf("listen %s %s: %v", network, listenAddr, err)
	}
	defer ln.Close()
	go func() {
		conn, err := ln.Accept()
		if err != nil {
			return
		}
		_ = conn.(*tls.Conn).Handshake()
		_ = conn.Close()
	}()

	cfg, err := GetTLSConfig(Option{
		TLSConfig:   &tls.Config{ServerName: serverName},
		Fingerprint: pin,
	})
	require.NoError(t, err)
	conn, err := tls.DialWithDialer(&net.Dialer{Timeout: 5 * time.Second}, network, ln.Addr().String(), cfg)
	if err != nil {
		return err
	}
	return conn.Close()
}

// A certificate pinned through a non-leaf CA must still be valid for the configured
// server identity, including IP literals for which no SNI is sent.
func TestFingerprintPinVerifiesConfiguredServerIdentity(t *testing.T) {
	type pinTarget int
	const (
		pinLeaf pinTarget = iota
		pinIntermediate
		pinRoot
	)
	pinFor := func(c pinnedChain, target pinTarget) string {
		switch target {
		case pinIntermediate:
			return CalculateFingerprint(c.interDER)
		case pinRoot:
			return CalculateFingerprint(c.rootDER)
		default:
			return CalculateFingerprint(c.leafDER)
		}
	}

	matchingSANs := func(t *testing.T) pinnedChain {
		return newPinnedChain(t, []string{"pinned.example"}, []net.IP{net.ParseIP("127.0.0.1"), net.ParseIP("::1")})
	}
	unrelatedSANs := func(t *testing.T) pinnedChain {
		return newPinnedChain(t, []string{"completely-unrelated.example"}, nil)
	}

	tests := []struct {
		name       string
		network    string
		listen     string
		serverName string
		chain      func(*testing.T) pinnedChain
		target     pinTarget
		wantErr    bool
	}{
		{"ipv4 literal intermediate pin unrelated leaf", "tcp4", "127.0.0.1:0", "127.0.0.1", unrelatedSANs, pinIntermediate, true},
		{"ipv4 literal root pin unrelated leaf", "tcp4", "127.0.0.1:0", "127.0.0.1", unrelatedSANs, pinRoot, true},
		{"ipv6 literal intermediate pin unrelated leaf", "tcp6", "[::1]:0", "::1", unrelatedSANs, pinIntermediate, true},
		{"bracketed ipv6 literal root pin unrelated leaf", "tcp6", "[::1]:0", "[::1]", unrelatedSANs, pinRoot, true},
		{"domain intermediate pin unrelated leaf", "tcp4", "127.0.0.1:0", "pinned.example", unrelatedSANs, pinIntermediate, true},

		{"ipv4 literal intermediate pin matching ip san", "tcp4", "127.0.0.1:0", "127.0.0.1", matchingSANs, pinIntermediate, false},
		{"ipv4 literal root pin matching ip san", "tcp4", "127.0.0.1:0", "127.0.0.1", matchingSANs, pinRoot, false},
		{"ipv6 literal intermediate pin matching ip san", "tcp6", "[::1]:0", "::1", matchingSANs, pinIntermediate, false},
		{"domain intermediate pin matching dns san", "tcp4", "127.0.0.1:0", "pinned.example", matchingSANs, pinIntermediate, false},
		// A leaf pin identifies the exact certificate, so no host name check applies.
		{"ipv4 literal leaf pin unrelated leaf", "tcp4", "127.0.0.1:0", "127.0.0.1", unrelatedSANs, pinLeaf, false},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			chain := tt.chain(t)
			err := handshakeWithPin(t, tt.network, tt.listen, chain, pinFor(chain, tt.target), tt.serverName)
			if tt.wantErr {
				require.Error(t, err)
			} else {
				require.NoError(t, err)
			}
		})
	}
}

func TestExpectedServerNamePrefersExplicitThenSNIThenConfig(t *testing.T) {
	require.Equal(t, "override.example", ExpectedServerName("sni.example", "cfg.example", "override.example"))
	require.Equal(t, "sni.example", ExpectedServerName("sni.example", "cfg.example", ""))
	require.Equal(t, "203.0.113.10", ExpectedServerName("", "203.0.113.10", ""))
	require.Equal(t, "", ExpectedServerName("", "", ""))
}
