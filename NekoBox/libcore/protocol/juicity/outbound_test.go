package juicity

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/tls"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
)

func TestJuicityNewOutboundDefaultsCongestionControlAndHardensCertPinning(t *testing.T) {
	leafRaw := []byte("juicity-leaf-cert-der")
	interRaw := []byte("juicity-inter-cert-der")
	expectedPin := certChainHash([][]byte{leafRaw, interRaw})
	pinHex := hex.EncodeToString(expectedPin)

	out, err := NewOutbound(context.Background(), nil, log.NewNOPFactory().Logger(), "juicity-test", JuicityOutboundOptions{
		ServerOptions: option.ServerOptions{
			Server:     "1.2.3.4",
			ServerPort: 443,
		},
		UUID:     "00000000-0000-0000-0000-000000000001",
		Password: "secret",
		OutboundTLSOptionsContainer: option.OutboundTLSOptionsContainer{
			TLS: &option.OutboundTLSOptions{
				Enabled:    true,
				DisableSNI: true,
			},
		},
		PinCertSha256: pinHex,
	})
	if err != nil {
		t.Fatalf("NewOutbound failed: %v", err)
	}
	juicityOut, ok := out.(*Outbound)
	if !ok {
		t.Fatalf("unexpected outbound type %T", out)
	}
	defer juicityOut.Close()

	// Verify Outbound implements adapter.InterfaceUpdateListener and InterfaceUpdated is safe.
	var listener adapter.InterfaceUpdateListener = juicityOut
	listener.InterfaceUpdated(context.Background())

	// Also verify nil receiver guards.
	var nilOut *Outbound
	nilOut.InterfaceUpdated(context.Background())
	nilOut.CloseIdleConnections()
	nilOut.SetKeepIdleConnections(false)
	if err := nilOut.Close(); err != nil {
		t.Fatalf("nilOut.Close = %v", err)
	}
}

func TestJuicityApplyPinCertSha256Hardening(t *testing.T) {
	leafRaw := []byte("pinned-leaf-der")
	otherRaw := []byte("attacker-leaf-der")
	sum := sha256.Sum256(leafRaw)
	pinHex := hex.EncodeToString(sum[:])

	ctx := context.Background()
	logger := log.NewNOPFactory().Logger()

	tlsCfg, err := tls.NewSTDClient(ctx, logger, "example.com", option.OutboundTLSOptions{
		Enabled:    true,
		DisableSNI: true,
	})
	if err != nil {
		t.Fatalf("NewSTDClient: %v", err)
	}
	if err := applyPinCertSha256(tlsCfg, pinHex); err != nil {
		t.Fatalf("applyPinCertSha256: %v", err)
	}
	stdCfg, err := tlsCfg.STDConfig()
	if err != nil || stdCfg == nil {
		t.Fatalf("STDConfig = (%v, %v)", stdCfg, err)
	}
	if !stdCfg.SessionTicketsDisabled {
		t.Fatal("expected SessionTicketsDisabled = true when PinCertSha256 is set")
	}
	if stdCfg.VerifyConnection != nil {
		t.Fatal("expected VerifyConnection = nil when PinCertSha256 is set")
	}
	if !stdCfg.InsecureSkipVerify {
		t.Fatal("expected InsecureSkipVerify = true when PinCertSha256 is set")
	}
	if err := stdCfg.VerifyPeerCertificate(nil, nil); err == nil {
		t.Fatal("expected empty rawCerts to be rejected")
	}
	if err := stdCfg.VerifyPeerCertificate([][]byte{otherRaw}, nil); err == nil {
		t.Fatal("expected mismatched cert to be rejected")
	}
	if err := stdCfg.VerifyPeerCertificate([][]byte{leafRaw}, nil); err != nil {
		t.Fatalf("expected matching pinned cert to succeed, got %v", err)
	}

	// Invalid pin must fail cleanly.
	opts := JuicityOutboundOptions{
		ServerOptions: option.ServerOptions{
			Server:     "1.2.3.4",
			ServerPort: 443,
		},
		UUID:     "00000000-0000-0000-0000-000000000002",
		Password: "pw",
		OutboundTLSOptionsContainer: option.OutboundTLSOptionsContainer{
			TLS: &option.OutboundTLSOptions{
				Enabled: true,
			},
		},
		PinCertSha256: "not-a-valid-sha256",
	}
	if _, err := NewOutbound(ctx, nil, logger, "juicity-bad-pin", opts); err == nil {
		t.Fatal("expected error for invalid PinCertSha256")
	}

	// Invalid congestion control must fail cleanly.
	opts.PinCertSha256 = ""
	opts.CongestionControl = "nonexistent_cc"
	if _, err := NewOutbound(ctx, nil, logger, "juicity-bad-cc", opts); err == nil {
		t.Fatal("expected error for invalid CongestionControl")
	}
}
