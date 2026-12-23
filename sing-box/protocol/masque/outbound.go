package masque

import (
	"context"
	"net"
	"os"
	"strings"
	"time"

	"github.com/metacubex/mihomo/adapter/outbound"
	C "github.com/metacubex/mihomo/constant"

	"github.com/sagernet/sing-box/adapter"
	outboundAdapter "github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/dialer"
	boxConstant "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/mihomo_adapter"
	"github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

func RegisterOutbound(registry *outboundAdapter.Registry) {
	outboundAdapter.Register[option.MasqueOutboundOptions](registry, boxConstant.TypeMasque, NewOutbound)
}

type Outbound struct {
	outboundAdapter.Adapter
	ctx    context.Context
	pool   *mihomo_adapter.ProxyPool
	logger log.ContextLogger
}

func NewOutbound(ctx context.Context, router adapter.Router, logger log.ContextLogger, tag string, options option.MasqueOutboundOptions) (adapter.Outbound, error) {
	options.Server = strings.Trim(strings.TrimSpace(options.Server), "[]")
	if options.ServerPort == 0 {
		options.ServerPort = 443
	}
	outboundDialer, err := dialer.New(ctx, options.DialerOptions, options.ServerIsDomain())
	if err != nil {
		return nil, err
	}
	outboundResolver, err := mihomo_adapter.NewOutboundResolver(ctx, options.DialerOptions, outboundDialer)
	if err != nil {
		return nil, err
	}

	udpEnabled := true
	if options.UDP != nil {
		udpEnabled = *options.UDP
	}

	ipv4 := strings.TrimSpace(options.LocalAddressIPv4)
	ipv6 := strings.TrimSpace(options.LocalAddressIPv6)
	if ipv4 == "" && ipv6 == "" {
		// Default Cloudflare WARP MASQUE client address if omitted
		ipv4 = "172.16.0.2/32"
	}

	dnsServers := options.DNS
	if options.RemoteDNSResolve && len(dnsServers) == 0 {
		// mihomo only creates the in-tunnel resolver when DNS servers are
		// configured; default to Cloudflare (reachable through WARP).
		dnsServers = []string{"1.1.1.1", "2606:4700:4700::1111"}
		if strings.TrimSpace(options.Network) == "h3-l4proxy" {
			// L4 proxy mode does not support UDP; query over TCP instead.
			dnsServers = []string{"tcp://1.1.1.1", "tcp://[2606:4700:4700::1111]"}
		}
	}

	targetResolver := mihomo_adapter.NewTargetResolver(ctx)
	masqueOpt := outbound.MasqueOption{
		BasicOption: outbound.BasicOption{
			IPVersion:      mihomo_adapter.MapDomainStrategy(options.DialerOptions),
			DialerForAPI:   mihomo_adapter.NewDialer(outboundDialer),
			Resolver:       outboundResolver,
			TargetResolver: targetResolver,
		},
		Name:                 tag,
		Server:               options.Server,
		Port:                 int(options.ServerPort),
		PrivateKey:           strings.TrimSpace(options.PrivateKey),
		PublicKey:            strings.TrimSpace(options.PublicKey),
		Ip:                   ipv4,
		Ipv6:                 ipv6,
		URI:                  strings.TrimSpace(options.URI),
		SNI:                  strings.TrimSpace(options.ServerName),
		MTU:                  options.MTU,
		UDP:                  udpEnabled,
		SkipCertVerify:       options.SkipCertVerify,
		Network:              strings.TrimSpace(options.Network),
		CongestionController: strings.TrimSpace(options.CongestionController),
		CWND:                 options.CWND,
		RemoteDnsResolve:     options.RemoteDNSResolve,
		Dns:                  dnsServers,
		// Bind proxied target domain resolution to this sing-box instance's own
		// DNSRouter so temporary test boxes stay isolated from process-global state.
		TargetResolver: targetResolver,
	}

	proxy, err := outbound.NewMasque(masqueOpt)
	if err != nil {
		return nil, err
	}

	networks := []string{N.NetworkTCP}
	if udpEnabled && proxy.SupportUDP() {
		networks = append(networks, N.NetworkUDP)
	}

	return &Outbound{
		Adapter: outboundAdapter.NewAdapterWithDialerOptions(boxConstant.TypeMasque, tag, networks, options.DialerOptions),
		ctx:     ctx,
		pool:    mihomo_adapter.NewProxyPool(proxy, func() (C.ProxyAdapter, error) { return outbound.NewMasque(masqueOpt) }),
		logger:  logger,
	}, nil
}

func buildMetadata(network C.NetWork, destination M.Socksaddr) *C.Metadata {
	meta := &C.Metadata{
		NetWork: network,
		DstPort: destination.Port,
	}
	if destination.IsIP() {
		meta.DstIP = destination.Addr
	} else {
		meta.Host = destination.Fqdn
	}
	return meta
}

var (
	_ adapter.InterfaceUpdateListener = (*Outbound)(nil)
	_ adapter.IdleConnectionKeeper    = (*Outbound)(nil)
)

func (h *Outbound) InterfaceUpdated(context.Context) { h.pool.Reset() }

func (h *Outbound) SetKeepIdleConnections(keep bool) { h.pool.SetKeepIdleConnections(keep) }

func (h *Outbound) CloseIdleConnections() { h.pool.CloseIdle() }

func (h *Outbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = h.Tag()
	metadata.Destination = destination
	switch N.NetworkName(network) {
	case N.NetworkTCP:
		h.logger.InfoContext(ctx, "masque outbound connection to ", destination)
		lease, err := h.pool.Acquire(ctx)
		if err != nil {
			return nil, err
		}
		defer lease.Release()
		conn, err := lease.Proxy().DialContext(lease.Context, buildMetadata(C.TCP, destination))
		if err == nil && conn == nil {
			err = os.ErrInvalid
		}
		release, err := lease.FinishStream(conn, err, false)
		if err != nil {
			return nil, err
		}
		return &trackedConn{conn, release}, nil
	case N.NetworkUDP:
		pc, err := h.ListenPacket(ctx, destination)
		if err != nil {
			return nil, err
		}
		return bufio.NewBindPacketConn(pc, destination), nil
	default:
		return nil, os.ErrInvalid
	}
}

func (h *Outbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = h.Tag()
	metadata.Destination = destination
	h.logger.InfoContext(ctx, "masque outbound packet connection to ", destination)
	meta := buildMetadata(C.UDP, destination)
	lease, err := h.pool.Acquire(ctx)
	if err != nil {
		return nil, err
	}
	defer lease.Release()
	pc, err := lease.Proxy().ListenPacketContext(lease.Context, meta)
	if err == nil && pc == nil {
		err = os.ErrInvalid
	}
	release, err := lease.FinishStream(pc, err, false)
	if err != nil {
		return nil, err
	}
	// mihomo resolved a domain destination into meta.DstIP and the returned
	// connection only accepts IP addresses; translate between them.
	return &trackedPacketConn{mihomo_adapter.WrapResolvedPacketConn(pc, meta, destination), release}, nil
}

type trackedConn struct {
	net.Conn
	release func()
}

func (c *trackedConn) Close() error {
	defer c.release()
	return c.Conn.Close()
}

func (c *trackedConn) Upstream() any {
	return c.Conn
}

type trackedPacketConn struct {
	net.PacketConn
	release func()
}

func (c *trackedPacketConn) Close() error {
	defer c.release()
	return c.PacketConn.Close()
}

func (c *trackedPacketConn) Upstream() any {
	return c.PacketConn
}

var _ adapter.Lifecycle = (*Outbound)(nil)

func (h *Outbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage == adapter.StartStateInitialize {
		h.pool.Start(h.ctx)
		scope.Add(h.Close)
	}
	return nil
}

func (h *Outbound) Close() error { return h.pool.Close(1500 * time.Millisecond) }
