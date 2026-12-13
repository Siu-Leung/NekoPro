package masque

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"net/netip"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/mihomo_adapter"
	"github.com/sagernet/sing/service"
)

type stubMasqueRouter struct {
	adapter.DNSRouter
}

func (stubMasqueRouter) Lookup(context.Context, string, adapter.DNSQueryOptions) ([]netip.Addr, error) {
	return nil, nil
}

type stubMasqueTransportMgr struct {
	adapter.DNSTransportManager
}

func (stubMasqueTransportMgr) Transport(string) (adapter.DNSTransport, bool) { return nil, false }
func (stubMasqueTransportMgr) Default() adapter.DNSTransport                 { return nil }

func generateKeyPairB64(t *testing.T) (string, string) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	privDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	pubDER, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	return base64.StdEncoding.EncodeToString(privDER), base64.StdEncoding.EncodeToString(pubDER)
}

func TestMasqueProtectHookLifecycleAndIdempotentClose(t *testing.T) {
	privB64, pubB64 := generateKeyPairB64(t)
	ctx := service.ContextWithDefaultRegistry(context.Background())
	service.MustRegister[adapter.DNSRouter](ctx, &stubMasqueRouter{})
	service.MustRegister[adapter.DNSTransportManager](ctx, &stubMasqueTransportMgr{})

	opts := option.MasqueOutboundOptions{
		ServerOptions:    option.ServerOptions{Server: "162.159.198.1", ServerPort: 443},
		PrivateKey:       privB64,
		PublicKey:        pubB64,
		LocalAddressIPv4: "172.16.0.2/32",
	}
	outAdapter, err := NewOutbound(ctx, nil, log.NewNOPFactory().Logger(), "masque-node", opts)
	if err != nil {
		t.Fatalf("NewOutbound: %v", err)
	}
	out := outAdapter.(*Outbound)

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

	old, err := out.pool.Acquire(ctx)
	if err != nil {
		t.Fatal(err)
	}
	out.InterfaceUpdated(ctx)
	fresh, err := out.pool.Acquire(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if old.Proxy() == fresh.Proxy() || old.Finish(nil, nil, false) == nil || fresh.Finish(nil, nil, false) != nil {
		t.Fatal("interface change did not isolate the old client")
	}
	old.Release()
	fresh.Release()
	if err := out.Close(); err != nil {
		t.Fatalf("first Close: %v", err)
	}
	if err := out.Close(); err != nil {
		t.Fatalf("second Close: %v", err)
	}
	if mihomo_adapter.HasActiveHookForContext(ctx) {
		t.Fatal("Close() did not release protect hook")
	}

	// Close() without Start() must also be safe and leak-free.
	unstarted, err := NewOutbound(ctx, nil, log.NewNOPFactory().Logger(), "masque-unstarted", opts)
	if err != nil {
		t.Fatalf("NewOutbound unstarted: %v", err)
	}
	if err := unstarted.(*Outbound).Close(); err != nil {
		t.Fatalf("unstarted Close: %v", err)
	}
	if mihomo_adapter.HasActiveHookForContext(ctx) {
		t.Fatal("unstarted outbound leaked protect hook")
	}
}

func TestMasqueL4ProxyAdvertisesTCPOnlyNetwork(t *testing.T) {
	privB64, pubB64 := generateKeyPairB64(t)
	ctx := service.ContextWithDefaultRegistry(context.Background())
	service.MustRegister[adapter.DNSRouter](ctx, &stubMasqueRouter{})
	service.MustRegister[adapter.DNSTransportManager](ctx, &stubMasqueTransportMgr{})

	defaultOut, err := NewOutbound(ctx, nil, log.NewNOPFactory().Logger(), "masque-h3", option.MasqueOutboundOptions{
		ServerOptions:    option.ServerOptions{Server: "162.159.198.1", ServerPort: 443},
		PrivateKey:       privB64,
		PublicKey:        pubB64,
		LocalAddressIPv4: "172.16.0.2/32",
		Network:          "h3",
	})
	if err != nil {
		t.Fatalf("NewOutbound h3: %v", err)
	}
	defer defaultOut.(*Outbound).Close()
	if got := defaultOut.Network(); len(got) != 2 || got[0] != "tcp" || got[1] != "udp" {
		t.Fatalf("expected h3 MASQUE networks [tcp udp], got %v", got)
	}

	l4Out, err := NewOutbound(ctx, nil, log.NewNOPFactory().Logger(), "masque-l4", option.MasqueOutboundOptions{
		ServerOptions: option.ServerOptions{Server: "162.159.198.1", ServerPort: 443},
		PrivateKey:    privB64,
		PublicKey:     pubB64,
		Network:       "h3-l4proxy",
	})
	if err != nil {
		t.Fatalf("NewOutbound h3-l4proxy: %v", err)
	}
	defer l4Out.(*Outbound).Close()
	if got := l4Out.Network(); len(got) != 1 || got[0] != "tcp" {
		t.Fatalf("expected h3-l4proxy MASQUE networks [tcp], got %v", got)
	}
}
