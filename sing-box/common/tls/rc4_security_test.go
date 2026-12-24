//go:build with_utls

package tls

import (
	"context"
	"crypto/ed25519"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha512"
	"crypto/x509"
	"net"
	"testing"
	"unsafe"

	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/logger"

	utls "github.com/metacubex/utls"
)

func TestRealityVerifierConstantTimeHMACSignature(t *testing.T) {
	pub, _, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	authKey := []byte("0123456789abcdef0123456789abcdef")
	mac := hmac.New(sha512.New, authKey)
	mac.Write(pub)
	validSig := mac.Sum(nil)

	setPeerCerts := func(uConn *utls.UConn, certs []*x509.Certificate) {
		*(*([]*x509.Certificate))(unsafe.Add(unsafe.Pointer(uConn.Conn), utlsPeerCertificatesField.Offset)) = certs
	}

	c1, c2 := net.Pipe()
	defer c1.Close()
	defer c2.Close()

	uConn := utls.UClient(c1, &utls.Config{ServerName: "example.com"}, utls.HelloChrome_Auto)
	setPeerCerts(uConn, []*x509.Certificate{{
		PublicKey: pub,
		Signature: validSig,
	}})
	v := &realityVerifier{
		UConn:      uConn,
		serverName: "example.com",
		authKey:    authKey,
	}
	if err := v.VerifyPeerCertificate(nil, nil); err != nil {
		t.Fatalf("VerifyPeerCertificate valid HMAC err = %v", err)
	}
	if !v.verified {
		t.Fatal("expected verified=true for matching REALITY HMAC signature")
	}

	badSig := append([]byte(nil), validSig...)
	badSig[len(badSig)-1] ^= 0xff
	setPeerCerts(uConn, []*x509.Certificate{{
		PublicKey: pub,
		Signature: badSig,
	}})
	vBad := &realityVerifier{
		UConn:      uConn,
		serverName: "example.com",
		authKey:    authKey,
	}
	_ = vBad.VerifyPeerCertificate(nil, nil)
	if vBad.verified {
		t.Fatal("expected verified=false for mismatched REALITY HMAC signature")
	}
}

func TestRealityVerifierGuardsNilAndEmptyCertificates(t *testing.T) {
	t.Run("nil UConn returns error without panic", func(t *testing.T) {
		v := &realityVerifier{}
		if err := v.VerifyPeerCertificate(nil, nil); err == nil {
			t.Fatal("expected error for nil UConn")
		}
	})

	t.Run("empty peerCertificates returns error without panic", func(t *testing.T) {
		c1, c2 := net.Pipe()
		defer c1.Close()
		defer c2.Close()

		uConn := utls.UClient(c1, &utls.Config{ServerName: "example.com"}, utls.HelloChrome_Auto)
		v := &realityVerifier{
			UConn:      uConn,
			serverName: "example.com",
		}
		if err := v.VerifyPeerCertificate(nil, nil); err == nil {
			t.Fatal("expected error when peerCertificates is empty")
		}
	})
}

func TestCertificatePublicKeySHA256DisablesSessionTicketsAndSkipsVerifyServerName(t *testing.T) {
	pin := make([]byte, 32)
	for i := range pin {
		pin[i] = byte(i + 1)
	}

	t.Run("STDClient", func(t *testing.T) {
		cfg, err := newSTDClient(context.Background(), logger.NOP(), "example.com", option.OutboundTLSOptions{
			Enabled:                    true,
			DisableSNI:                 true,
			CertificatePublicKeySHA256: [][]byte{pin},
		}, false, nil, false)
		if err != nil {
			t.Fatalf("newSTDClient: %v", err)
		}
		stdCfg := cfg.(*STDClientConfig)
		if !stdCfg.config.SessionTicketsDisabled {
			t.Fatal("expected SessionTicketsDisabled=true when CertificatePublicKeySHA256 is set")
		}
		if stdCfg.verifyServerName {
			t.Fatal("expected verifyServerName=false when CertificatePublicKeySHA256 is set")
		}
		if stdCfg.config.VerifyConnection != nil {
			t.Fatal("expected VerifyConnection=nil when CertificatePublicKeySHA256 is set")
		}
	})

	t.Run("UTLSClient", func(t *testing.T) {
		cfg, err := newUTLSClient(context.Background(), logger.NOP(), "example.com", option.OutboundTLSOptions{
			Enabled:                    true,
			DisableSNI:                 true,
			CertificatePublicKeySHA256: [][]byte{pin},
			UTLS: &option.OutboundUTLSOptions{
				Enabled:     true,
				Fingerprint: "chrome",
			},
		}, false, nil, false)
		if err != nil {
			t.Fatalf("newUTLSClient: %v", err)
		}
		uCfg := cfg.(*UTLSClientConfig)
		if !uCfg.config.SessionTicketsDisabled {
			t.Fatal("expected SessionTicketsDisabled=true when CertificatePublicKeySHA256 is set")
		}
		if uCfg.verifyServerName {
			t.Fatal("expected verifyServerName=false when CertificatePublicKeySHA256 is set")
		}
		if uCfg.config.InsecureServerNameToVerify != "" {
			t.Fatalf("expected empty InsecureServerNameToVerify, got %q", uCfg.config.InsecureServerNameToVerify)
		}
	})
}
