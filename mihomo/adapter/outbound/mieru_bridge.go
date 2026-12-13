package outbound

import (
	"context"
	"net"
	"sync/atomic"

	mieruclient "github.com/enfein/mieru/v3/apis/client"
	mierucommon "github.com/enfein/mieru/v3/apis/common"
	C "github.com/metacubex/mihomo/constant"
	"google.golang.org/protobuf/proto"
)

// mieru.go is unmodified MetaCubeX/mihomo v1.19.35. Keep Android-specific
// configuration and lifetime handling at the client API boundary.
type MieruBridgeOption struct {
	MieruOption
	MTU      int32                   `proxy:"mtu,omitempty"`
	Resolver mierucommon.DNSResolver `proxy:"-"`
}

type MieruBridge struct {
	*Mieru
	session *mieruBridgeClient
}

type mieruBridgeClient struct {
	mieruclient.Client
	resolver mierucommon.DNSResolver
	closed   atomic.Bool
}

func NewMieruBridge(option MieruBridgeOption) (*MieruBridge, error) {
	m, err := NewMieru(option.MieruOption)
	if err != nil {
		return nil, err
	}
	m.SetTargetResolver(option.TargetResolver)
	if option.Transport == "UDP" && option.MTU != 0 {
		cfg, err := m.client.Load()
		if err != nil {
			return nil, err
		}
		cfg.Profile.Mtu = proto.Int32(option.MTU)
		if err = m.client.Store(cfg); err != nil {
			return nil, err
		}
	}
	session := &mieruBridgeClient{Client: m.client, resolver: option.Resolver}
	m.client = session
	return &MieruBridge{Mieru: m, session: session}, nil
}

// Upstream lazily loads the profile under Mieru.mu on every cold start.
// Prevent a late UDP lookup from restarting a retired outbound.
func (c *mieruBridgeClient) Load() (*mieruclient.ClientConfig, error) {
	if c.closed.Load() {
		return nil, net.ErrClosed
	}
	return c.Client.Load()
}

func (c *mieruBridgeClient) Store(cfg *mieruclient.ClientConfig) error {
	if c.resolver != nil {
		cfg.Resolver = c.resolver
	}
	return c.Client.Store(cfg)
}

func (c *mieruBridgeClient) DialContext(ctx context.Context, addr net.Addr) (net.Conn, error) {
	if c.closed.Load() {
		return nil, net.ErrClosed
	}
	conn, err := c.Client.DialContext(ctx, addr)
	if err == nil && c.closed.Load() {
		err = net.ErrClosed
	}
	if err != nil && conn != nil {
		// A failed SOCKS handshake may still return a live mux session.
		_ = conn.Close()
		return nil, err
	}
	return conn, err
}

func (m *MieruBridge) ListenPacketContext(ctx context.Context, metadata *C.Metadata) (C.PacketConn, error) {
	if m.session.closed.Load() {
		return nil, net.ErrClosed
	}
	return m.Mieru.ListenPacketContext(ctx, metadata)
}

func (m *MieruBridge) Close() error {
	m.session.closed.Store(true)
	return m.Mieru.Close()
}
