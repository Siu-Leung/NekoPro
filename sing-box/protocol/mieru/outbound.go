package mieru

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"os"
	"strings"

	"time"

	mierucommon "github.com/enfein/mieru/v3/apis/common"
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
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

var mieruCloseTimeout = 1500 * time.Millisecond

func RegisterOutbound(registry *outboundAdapter.Registry) {
	outboundAdapter.Register[option.MieruOutboundOptions](registry, boxConstant.TypeMieru, NewOutbound)
}

type Outbound struct {
	outboundAdapter.Adapter
	ctx    context.Context
	pool   *mihomo_adapter.ProxyPool
	early  bool
	logger log.ContextLogger
}

// normalizeMieruPortRange normalizes whitespace and converts colon-delimited
// port ranges (e.g. "20000:20100" or "20000 : 20100") to the hyphen-delimited
// format ("20000-20100") required by mihomo's Mieru validator.
func normalizeMieruPortRange(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return ""
	}
	if start, end, found := strings.Cut(trimmed, ":"); found && !strings.Contains(trimmed, "-") {
		return strings.TrimSpace(start) + "-" + strings.TrimSpace(end)
	}
	if start, end, found := strings.Cut(trimmed, "-"); found {
		return strings.TrimSpace(start) + "-" + strings.TrimSpace(end)
	}
	return trimmed
}

func NewOutbound(ctx context.Context, router adapter.Router, logger log.ContextLogger, tag string, options option.MieruOutboundOptions) (adapter.Outbound, error) {
	options.Server = strings.Trim(strings.TrimSpace(options.Server), "[]")
	outboundDialer, err := dialer.New(ctx, options.DialerOptions, options.ServerIsDomain())
	if err != nil {
		return nil, err
	}

	udpEnabled := true
	if options.UDP != nil {
		udpEnabled = *options.UDP
	}
	transport := strings.ToUpper(strings.TrimSpace(options.Transport))
	if transport == "" {
		transport = "TCP"
	}

	port := int(options.ServerPort)
	portRange := normalizeMieruPortRange(options.PortRange)
	if portRange != "" {
		port = 0
	}

	mieruOpt := outbound.MieruBridgeOption{
		MTU: options.MTU,
		MieruOption: outbound.MieruOption{
			BasicOption: outbound.BasicOption{
				IPVersion:      mihomo_adapter.MapDomainStrategy(options.DialerOptions),
				DialerForAPI:   mihomo_adapter.NewDialer(outboundDialer),
				TargetResolver: mihomo_adapter.NewTargetResolver(ctx),
			},
			Name:           tag,
			Server:         options.Server,
			Port:           port,
			PortRange:      portRange,
			Transport:      transport,
			UDP:            udpEnabled,
			UserName:       options.UserName,
			Password:       options.Password,
			Multiplexing:   strings.ToUpper(strings.TrimSpace(options.Multiplexing)),
			HandshakeMode:  strings.ToUpper(strings.TrimSpace(options.HandshakeMode)),
			TrafficPattern: strings.TrimSpace(options.TrafficPattern),
		},
	}

	strategy := boxConstant.DomainStrategy(options.DomainStrategy)
	if options.DomainResolver != nil && options.DomainResolver.Strategy != option.DomainStrategy(boxConstant.DomainStrategyAsIS) {
		strategy = boxConstant.DomainStrategy(options.DomainResolver.Strategy)
	}
	if options.DomainResolver != nil && options.DomainResolver.Server != "" {
		dnsRouter := service.FromContext[adapter.DNSRouter](ctx)
		transports := service.FromContext[adapter.DNSTransportManager](ctx)
		if dnsRouter == nil || transports == nil {
			return nil, E.New("missing DNS router or transport manager for mieru domain_resolver: ", options.DomainResolver.Server)
		}
		tr, loaded := transports.Transport(options.DomainResolver.Server)
		if !loaded {
			return nil, E.New("domain resolver not found: ", options.DomainResolver.Server)
		}
		if tr.Type() == boxConstant.DNSTypeFakeIP {
			return nil, E.New("fakeip DNS transport cannot be used as mieru domain_resolver: ", options.DomainResolver.Server)
		}
		queryOptions, err := dialer.NewDNSQueryOptions(ctx, options.DomainResolver, false)
		if err != nil {
			return nil, err
		}
		queryOptions.Strategy = strategy
		queryOptions.LookupStrategy = strategy
		mieruOpt.Resolver = &singBoxMieruResolver{
			router:       dnsRouter,
			transports:   transports,
			serverTag:    options.DomainResolver.Server,
			queryOptions: queryOptions,
		}
	} else if resolveDialer, ok := outboundDialer.(dialer.ResolveDialer); ok {
		if dnsRouter := service.FromContext[adapter.DNSRouter](ctx); dnsRouter != nil {
			queryOptions := resolveDialer.QueryOptions()
			if queryOptions.Transport != nil && queryOptions.Transport.Type() == boxConstant.DNSTypeFakeIP {
				return nil, E.New("fakeip DNS transport cannot be used as mieru domain_resolver")
			}
			if queryOptions.Transport != nil {
				mieruOpt.Resolver = &singBoxMieruResolver{
					router:       dnsRouter,
					transports:   service.FromContext[adapter.DNSTransportManager](ctx),
					queryOptions: queryOptions,
				}
			} else if strategy == boxConstant.DomainStrategyAsIS && queryOptions.Strategy != boxConstant.DomainStrategyAsIS {
				strategy = queryOptions.Strategy
			}
		}
	}
	if mieruOpt.Resolver == nil {
		if dnsRouter := service.FromContext[adapter.DNSRouter](ctx); dnsRouter != nil {
			if transports := service.FromContext[adapter.DNSTransportManager](ctx); transports != nil {
				var queryOptions adapter.DNSQueryOptions
				serverTag := ""
				if tr, ok := transports.Transport("dns-direct"); ok && tr.Type() != boxConstant.DNSTypeFakeIP {
					serverTag = "dns-direct"
					queryOptions.Transport = tr
				} else if tr, ok := transports.Transport("dns-local"); ok && tr.Type() != boxConstant.DNSTypeFakeIP {
					serverTag = "dns-local"
					queryOptions.Transport = tr
				} else if def := transports.Default(); def != nil && def.Type() != boxConstant.DNSTypeFakeIP {
					queryOptions.Transport = def
				}
				if queryOptions.Transport != nil {
					queryOptions.Strategy = strategy
					queryOptions.LookupStrategy = strategy
					mieruOpt.Resolver = &singBoxMieruResolver{
						router:       dnsRouter,
						transports:   transports,
						serverTag:    serverTag,
						queryOptions: queryOptions,
					}
				}
			}
		}
	}

	proxy, err := outbound.NewMieruBridge(mieruOpt)
	if err != nil {
		return nil, err
	}

	networks := []string{N.NetworkTCP}
	if udpEnabled {
		networks = append(networks, N.NetworkUDP)
	}

	return &Outbound{
		Adapter: outboundAdapter.NewAdapterWithDialerOptions(boxConstant.TypeMieru, tag, networks, options.DialerOptions),
		ctx:     ctx,
		early:   mieruOpt.HandshakeMode == "HANDSHAKE_NO_WAIT",
		pool:    mihomo_adapter.NewProxyPool(proxy, func() (C.ProxyAdapter, error) { return outbound.NewMieruBridge(mieruOpt) }),

		logger: logger,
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

func (h *Outbound) dialContext(lease *mihomo_adapter.Lease) context.Context {
	if !h.early {
		return lease.Context
	}
	record := lease.DeferHandshake()
	return outbound.WithMieruHandshakeResult(lease.Context, func(err error) {
		if err == nil || mieruHandshakeFailure(err) {
			record(err != nil)
		}
	})
}

func (h *Outbound) InterfaceUpdated(context.Context) { h.pool.Reset() }

func (h *Outbound) SetKeepIdleConnections(keep bool) { h.pool.SetKeepIdleConnections(keep) }

func (h *Outbound) CloseIdleConnections() { h.pool.CloseIdle() }

func (h *Outbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = h.Tag()
	metadata.Destination = destination
	switch N.NetworkName(network) {
	case N.NetworkTCP:
		h.logger.InfoContext(ctx, "mieru outbound connection to ", destination)
		lease, err := h.pool.Acquire(ctx)
		if err != nil {
			return nil, err
		}
		defer lease.Release()
		conn, err := lease.Proxy().DialContext(h.dialContext(lease), buildMetadata(C.TCP, destination))
		release, err := lease.FinishStream(conn, err, mieruHandshakeFailure(err))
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
	h.logger.InfoContext(ctx, "mieru outbound packet connection to ", destination)
	meta := buildMetadata(C.UDP, destination)
	lease, err := h.pool.Acquire(ctx)
	if err != nil {
		return nil, err
	}
	defer lease.Release()
	pc, err := lease.Proxy().ListenPacketContext(h.dialContext(lease), meta)
	release, err := lease.FinishStream(pc, err, mieruHandshakeFailure(err))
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
func (c *trackedConn) Upstream() any { return c.Conn }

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

func (h *Outbound) Close() error { return h.pool.Close(mieruCloseTimeout) }

type singBoxMieruResolver struct {
	router       adapter.DNSRouter
	transports   adapter.DNSTransportManager
	serverTag    string
	queryOptions adapter.DNSQueryOptions
}

var _ mierucommon.DNSResolver = (*singBoxMieruResolver)(nil)

func (r *singBoxMieruResolver) LookupIP(ctx context.Context, network, host string) ([]net.IP, error) {
	if ip, err := netip.ParseAddr(host); err == nil {
		unmapped := ip.Unmap()
		switch network {
		case "ip4":
			if !unmapped.Is4() {
				return nil, os.ErrNotExist
			}
		case "ip6":
			if !ip.Is6() || ip.Is4In6() {
				return nil, os.ErrNotExist
			}
		}
		return []net.IP{unmapped.AsSlice()}, nil
	}
	if r.router == nil {
		return nil, os.ErrNotExist
	}
	queryOptions := r.queryOptions
	if r.serverTag != "" {
		if r.transports == nil {
			return nil, os.ErrNotExist
		}
		tr, loaded := r.transports.Transport(r.serverTag)
		if !loaded || tr == nil || tr.Type() == boxConstant.DNSTypeFakeIP {
			return nil, os.ErrNotExist
		}
		queryOptions.Transport = tr
	}
	if queryOptions.Transport != nil && queryOptions.Transport.Type() == boxConstant.DNSTypeFakeIP {
		return nil, os.ErrNotExist
	}
	switch network {
	case "ip4":
		queryOptions.Strategy = boxConstant.DomainStrategyIPv4Only
		queryOptions.LookupStrategy = boxConstant.DomainStrategyIPv4Only
	case "ip6":
		queryOptions.Strategy = boxConstant.DomainStrategyIPv6Only
		queryOptions.LookupStrategy = boxConstant.DomainStrategyIPv6Only
	}
	addrs, err := r.router.Lookup(ctx, host, queryOptions)
	if err != nil {
		return nil, err
	}
	ips := make([]net.IP, 0, len(addrs))
	for _, addr := range addrs {
		unmapped := addr.Unmap()
		switch network {
		case "ip4":
			if !unmapped.Is4() {
				continue
			}
		case "ip6":
			if !addr.Is6() || addr.Is4In6() {
				continue
			}
		}
		ips = append(ips, unmapped.AsSlice())
	}
	if len(ips) == 0 {
		return nil, os.ErrNotExist
	}
	return ips, nil
}

// v3.40.0 wraps the session timeout as text. A SOCKS reply code indicates
// a reachable server and must not tear down unrelated sessions.
func mieruHandshakeFailure(err error) bool {
	if err == nil {
		return false
	}
	if errors.Is(err, outbound.ErrMieruHandshakeFailure) {
		return true
	}
	msg := err.Error()
	return strings.Contains(msg, "failed to read socks5 connection response from the server:") &&
		(strings.HasSuffix(msg, "TIMEOUT") || strings.HasSuffix(msg, "EOF") || errors.Is(err, context.DeadlineExceeded))
}
