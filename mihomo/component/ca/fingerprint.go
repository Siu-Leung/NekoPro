package ca

import (
	"bytes"
	"crypto/sha256"
	"crypto/x509"
	"encoding/hex"
	"fmt"
	"strings"
	"time"
)

// ExpectedServerName returns the host name the peer certificate must be valid for in a
// VerifyConnection callback. [tls.ConnectionState.ServerName] only carries the SNI that was
// actually sent, which is empty when the configured ServerName is an IP literal, so the
// configured name is used as a fallback to keep IP SAN verification.
func ExpectedServerName(stateServerName, configServerName, nameCertVerify string) string {
	if nameCertVerify != "" {
		return nameCertVerify
	}
	if stateServerName != "" {
		return stateServerName
	}
	return configServerName
}

// NewFingerprintVerifier returns a function that verifies whether a certificate's SHA-256 fingerprint matches the given one.
func NewFingerprintVerifier(fingerprint string, time func() time.Time) (func(certs []*x509.Certificate, serverName string) error, error) {
	if strings.Contains(fingerprint, ",") {
		var verifiers []func([]*x509.Certificate, string) error
		for _, pin := range strings.Split(fingerprint, ",") {
			verify, err := NewFingerprintVerifier(pin, time)
			if err != nil {
				return nil, err
			}
			verifiers = append(verifiers, verify)
		}
		return func(certs []*x509.Certificate, serverName string) error {
			for _, verify := range verifiers {
				if verify(certs, serverName) == nil {
					return nil
				}
			}
			return errNotMatch
		}, nil
	}
	switch fingerprint {
	case "chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq", "random", "randomized": // WTF???
		return nil, fmt.Errorf("`fingerprint` is used for TLS certificate pinning. If you need to specify the browser fingerprint, use `client-fingerprint`")
	}
	fingerprint = strings.TrimSpace(strings.Replace(fingerprint, ":", "", -1))
	fpByte, err := hex.DecodeString(fingerprint)
	if err != nil {
		return nil, fmt.Errorf("fingerprint string decode error: %w", err)
	}

	if len(fpByte) != 32 {
		return nil, fmt.Errorf("fingerprint string length error,need sha256 fingerprint")
	}

	return func(certs []*x509.Certificate, serverName string) error {
		// ssl pining
		for i, cert := range certs {
			hash := sha256.Sum256(cert.Raw)
			if bytes.Equal(fpByte, hash[:]) {
				if i > 0 {
					// When the fingerprint matches a non-leaf certificate,
					// the certificate chain validity is verified using the certificate as the trusted root certificate.
					// Fail closed if serverName is empty because x509.VerifyOptions{DNSName: ""}
					// silently disables all hostname and IP SAN checks.
					if strings.TrimSpace(serverName) == "" {
						return fmt.Errorf("tls: non-leaf fingerprint pinning requires an expected server name")
					}
					opts := x509.VerifyOptions{
						Roots:         x509.NewCertPool(),
						Intermediates: x509.NewCertPool(),
						DNSName:       serverName,
					}
					if time != nil {
						opts.CurrentTime = time()
					}
					opts.Roots.AddCert(certs[i])
					for _, cert := range certs[1 : i+1] { // stop at i
						opts.Intermediates.AddCert(cert)
					}
					_, err := certs[0].Verify(opts)
					return err
				}
				return nil
			}
		}
		return errNotMatch
	}, nil
}

// CalculateFingerprint computes the SHA-256 fingerprint of the given DER-encoded certificate and returns it as a hex string.
func CalculateFingerprint(certDER []byte) string {
	hash := sha256.Sum256(certDER)
	return hex.EncodeToString(hash[:])
}
