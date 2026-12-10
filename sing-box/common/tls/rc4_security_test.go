//go:build with_utls

package tls

import (
	"context"
	"net"
	"testing"

	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/logger"

	utls "github.com/metacubex/utls"
)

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
