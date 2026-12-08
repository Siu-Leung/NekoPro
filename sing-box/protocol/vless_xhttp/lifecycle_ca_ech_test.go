package vless_xhttp

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"math/big"
	"net/netip"
	"strings"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/mihomo_adapter"
	"github.com/sagernet/sing/service"
)

type stubDNSRouter struct {
	adapter.DNSRouter
}

func (stubDNSRouter) Lookup(context.Context, string, adapter.DNSQueryOptions) ([]netip.Addr, error) {
	return nil, nil
}

type stubTransportMgr struct {
	adapter.DNSTransportManager
}

func (stubTransportMgr) Transport(string) (adapter.DNSTransport, bool) { return nil, false }
func (stubTransportMgr) Default() adapter.DNSTransport                 { return nil }

func generateTestCAPEM(t *testing.T) string {
	t.Helper()
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber:          big.NewInt(7),
		Subject:               pkix.Name{CommonName: "vless-ca.example"},
		DNSNames:              []string{"vless-ca.example"},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(24 * time.Hour),
		KeyUsage:              x509.KeyUsageCertSign | x509.KeyUsageDigitalSignature,
		BasicConstraintsValid: true,
		IsCA:                  true,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &priv.PublicKey, priv)
	if err != nil {
		t.Fatal(err)
	}
	return string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}))
}

func TestNewOutboundCustomCAPEMAndECHPEMAndHookLifecycle(t *testing.T) {
	ctx := service.ContextWithDefaultRegistry(context.Background())
	service.MustRegister[adapter.DNSRouter](ctx, &stubDNSRouter{})
	service.MustRegister[adapter.DNSTransportManager](ctx, &stubTransportMgr{})
	logger := log.NewNOPFactory().Logger()

	// 1. Invalid server CA PEM in options.Certificate fails fast without leaking hook refcount.
	badOpts := option.VlessXHTTPOutboundOptions{
		ServerOptions: option.ServerOptions{Server: "198.51.100.10", ServerPort: 443},
		UUID:          "00000000-0000-4000-8000-000000000001",
		TLS:           true,
		Certificate:   "-----BEGIN CERTIFICATE-----\nINVALID\n-----END CERTIFICATE-----",
	}
	if _, err := NewOutbound(ctx, nil, logger, "bad-ca", badOpts); err == nil || !strings.Contains(err.Error(), "custom CA") {
		t.Fatalf("expected invalid custom CA error, got %v", err)
	}
	if mihomo_adapter.HasActiveHookForContext(ctx) {
		t.Fatal("failed NewOutbound leaked protect hook")
	}

	// 2. Valid server CA PEM (without client private key) + PEM-wrapped ECH config succeeds!
	echPEM := string(pem.EncodeToMemory(&pem.Block{
		Type:  "ECH CONFIGS",
		Bytes: []byte{0x00, 0x08, 0xfe, 0x0d, 0x00, 0x04, 0xaa, 0xbb},
	}))
	validOpts := option.VlessXHTTPOutboundOptions{
		ServerOptions: option.ServerOptions{Server: "198.51.100.10", ServerPort: 443},
		UUID:          "00000000-0000-4000-8000-000000000001",
		TLS:           true,
		ServerName:    "vless-ca.example",
		Certificate:   generateTestCAPEM(t),
		ECHEnabled:    true,
		ECHConfig:     echPEM,
	}
	outAdapter, err := NewOutbound(ctx, nil, logger, "valid-vless-xhttp", validOpts)
	if err != nil {
		t.Fatalf("NewOutbound with server CA PEM and ECH PEM failed: %v", err)
	}
	out := outAdapter.(*Outbound)

	// Hook must NOT be installed during NewOutbound (prevents refcount leak if box.New aborts before Start).
	if mihomo_adapter.HasActiveHookForContext(ctx) {
		t.Fatal("NewOutbound installed protect hook before Start()")
	}

	var scope adapter.Scope
	if err := out.Start(adapter.StartStateInitialize, &scope); err != nil {
		t.Fatalf("Start: %v", err)
	}
	if !mihomo_adapter.HasActiveHookForContext(ctx) {
		t.Fatal("Start(StartStateInitialize) did not install protect hook")
	}

	// Idempotent Close releases hook cleanly.
	if err := out.Close(); err != nil {
		t.Fatalf("first Close: %v", err)
	}
	if err := out.Close(); err != nil {
		t.Fatalf("second Close: %v", err)
	}
	if mihomo_adapter.HasActiveHookForContext(ctx) {
		t.Fatal("Close() did not release protect hook")
	}

	// 3. Close() without Start() must be completely safe and idempotent.
	unstartedAdapter, err := NewOutbound(ctx, nil, logger, "unstarted", validOpts)
	if err != nil {
		t.Fatalf("NewOutbound unstarted: %v", err)
	}
	unstarted := unstartedAdapter.(*Outbound)
	if err := unstarted.Close(); err != nil {
		t.Fatalf("unstarted Close: %v", err)
	}
	if mihomo_adapter.HasActiveHookForContext(ctx) {
		t.Fatal("unstarted outbound leaked protect hook")
	}
}
