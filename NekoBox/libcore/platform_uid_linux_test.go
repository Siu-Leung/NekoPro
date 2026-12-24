//go:build linux

package libcore

import (
	"errors"
	"net/netip"
	"os"
	"slices"
	"testing"

	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/option"
	tun "github.com/sagernet/sing-tun"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
	"golang.org/x/sys/unix"
)

// fdOnlyTun owns the duplicated descriptor without probing it; the stack is never started.
type fdOnlyTun struct{ fd int }

func (t *fdOnlyTun) Read([]byte) (int, error)             { return 0, os.ErrClosed }
func (t *fdOnlyTun) Write(p []byte) (int, error)          { return len(p), nil }
func (t *fdOnlyTun) Name() (string, error)                { return "tun-test", nil }
func (t *fdOnlyTun) Start() error                         { return nil }
func (t *fdOnlyTun) Close() error                         { return unix.Close(t.fd) }
func (t *fdOnlyTun) UpdateRouteOptions(tun.Options) error { return nil }

type testUIDPlatform struct {
	BoxPlatformInterface
	clients           []string
	failOpen          bool
	uid               int32
	lookups, packages int
}

func (p *testUIDPlatform) OpenTun(_, _ string, clients *TunClientAddresses) (int, error) {
	for _, host := range p.clients {
		clients.Add(host)
	}
	if p.failOpen {
		return -1, errors.New("establish failed")
	}
	// No TUN or network access: the stack is never started on this descriptor.
	return unix.Open(os.DevNull, unix.O_RDWR|unix.O_CLOEXEC, 0)
}

func (p *testUIDPlatform) FindConnectionOwner(int32, string, int32, string, int32) (int32, error) {
	p.lookups++
	return p.uid, nil
}

func (p *testUIDPlatform) PackageNameByUid(int32) (string, error) {
	p.packages++
	return "example.app", nil
}

func TestAndroidTunUIDRules(t *testing.T) {
	orig, proc, origNewTun := intfBox, useProcfs, newTunDevice
	t.Cleanup(func() { intfBox, useProcfs, newTunDevice = orig, proc, origNewTun })
	newTunDevice = func(options tun.Options) (tun.Tun, error) {
		return &fdOnlyTun{fd: options.FileDescriptor}, nil
	}
	const v4, v6 = "172.19.0.1", "fdfe:dcba:9876::1"
	platform := &testUIDPlatform{clients: []string{v4, v6}, uid: 12345}
	intfBox, useProcfs = platform, false

	w := newBoxPlatformInterfaceWrapper(false)
	ctx := box.Context(t.Context(), nekoboxAndroidInboundRegistry(), nekoboxAndroidOutboundRegistry(), nekoboxAndroidEndpointRegistry(),
		nekoboxAndroidDNSTransportRegistry(nil), nekoboxAndroidServiceRegistry(), nekoboxAndroidCertificateProviderRegistry())
	ctx = service.ContextWith[adapter.PlatformInterface](ctx, w)
	opts, err := decodeLegacyDNSConfig(ctx, `{
        "log":{"disabled":true},"outbounds":[{"type":"direct","tag":"direct"}],
        "route":{"auto_detect_interface":true,"rules":[
            {"user_id":[12345],"port":[53],"action":"hijack-dns"},
            {"user_id":[12345],"action":"reject","method":"drop"}
        ]}
    }`)
	if err != nil {
		t.Fatal(err)
	}
	instance, err := box.New(box.Options{Context: ctx, Options: opts})
	if err != nil {
		t.Fatal(err)
	}
	defer instance.Close()
	if err = instance.Start(); err != nil {
		t.Fatal(err)
	}

	open := func(w *boxPlatformInterfaceWrapper) error {
		// Config can disagree with the GUI. It must never contribute extra hosts.
		dev, err := w.OpenInterface(&tun.Options{EXP_ExternalConfiguration: true,
			Inet4Address: []netip.Prefix{netip.MustParsePrefix("192.0.2.8/24")}}, option.TunPlatformOptions{})
		if err == nil {
			t.Cleanup(func() { _ = dev.Close() })
		}
		return err
	}
	platform.failOpen = true
	if err = open(w); err == nil || len(w.MyInterfaceAddress()) != 0 {
		t.Fatal("failed open published addresses")
	}
	platform.failOpen = false
	if err = open(w); err != nil {
		t.Fatal(err)
	}
	hosts := w.MyInterfaceAddress()
	if !slices.Equal(hosts, []netip.Addr{netip.MustParseAddr(v4), netip.MustParseAddr(v6)}) {
		t.Fatalf("registered %v", hosts)
	}
	hosts[0] = netip.Addr{} // mutating a caller's copy must not affect matching

	check := func(host, network string, port uint16, want adapter.PreMatchAction) {
		t.Helper()
		src, dst := netip.MustParseAddr(host), netip.MustParseAddr("192.0.2.1")
		if src.Is6() {
			dst = netip.MustParseAddr("2001:db8::1")
		}
		result := instance.Router().PreMatch(adapter.InboundContext{
			Inbound: "tun-in", InboundType: "tun", Network: network,
			Source: M.SocksaddrFrom(src, 31000), Destination: M.SocksaddrFrom(dst, port),
		}, nil)
		if result.Action != want {
			t.Fatalf("%s %s/%d: got %d, want %d", host, network, port, result.Action, want)
		}
	}
	for _, host := range platform.clients {
		check(host, "tcp", 443, adapter.PreMatchDrop)
		check(host, "udp", 443, adapter.PreMatchDrop)
		check(host, "udp", 53, adapter.PreMatchHijackDNS)
	}
	for _, host := range []string{"172.19.0.2", "fdfe:dcba:9876::2", "192.0.2.8"} {
		check(host, "tcp", 443, adapter.PreMatchContinue)
	}
	if platform.lookups != 6 {
		t.Fatalf("owner lookups: %d, want 6", platform.lookups)
	}
	platform.uid = -1
	check(v4, "tcp", 444, adapter.PreMatchContinue)
	if platform.lookups != 7 || platform.packages != 6 {
		t.Fatal("unknown UID must not be attributed to a package")
	}

	platform.clients = []string{v6}
	next := newBoxPlatformInterfaceWrapper(false)
	if err = open(next); err != nil {
		t.Fatal(err)
	}
	if err = instance.Close(); err != nil {
		t.Fatal(err)
	}
	if len(w.MyInterfaceAddress()) != 0 || !slices.Equal(next.MyInterfaceAddress(), []netip.Addr{netip.MustParseAddr(v6)}) {
		t.Fatal("addresses must follow their box lifetime")
	}
}

type sharedUIDPlatform struct {
	testUIDPlatform
	names string
}

func (p *sharedUIDPlatform) PackageNameByUid(int32) (string, error) { return p.names, nil }

func TestConnectionOwnerPackageList(t *testing.T) {
	original, oldProc := intfBox, useProcfs
	defer func() { intfBox, useProcfs = original, oldProc }()
	p := &sharedUIDPlatform{}
	p.uid = 12345
	intfBox, useProcfs = p, false
	w := newBoxPlatformInterfaceWrapper(false)
	for names, want := range map[string][]string{"": nil, "one.example\ntwo.example": {"one.example", "two.example"}} {
		p.names = names
		result, err := w.FindConnectionOwner(&adapter.FindConnectionOwnerRequest{SourceAddress: "127.0.0.1", DestinationAddress: "127.0.0.1"})
		if err != nil || !slices.Equal(result.AndroidPackageNames, want) {
			t.Fatalf("owner=%v err=%v", result, err)
		}
	}
}
