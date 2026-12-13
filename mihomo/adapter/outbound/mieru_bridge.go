package outbound

import (
	"context"
	"net"
	"sync"
	"sync/atomic"
	"time"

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
	gate     sync.Mutex
	pending  sync.WaitGroup
	lifetime context.Context
	cancel   context.CancelFunc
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
	lifetime, cancel := context.WithCancel(context.Background())
	session := &mieruBridgeClient{Client: m.client, resolver: option.Resolver, lifetime: lifetime, cancel: cancel}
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

// The client API does not expose a session until its SOCKS handshake has
// completed. Detach a cancelled caller while retaining ownership of any late
// result. Stop must run after underlay creation, or a late underlay can be
// registered on an already stopped mux (mieru v3.40.0).
func (c *mieruBridgeClient) DialContext(ctx context.Context, addr net.Addr) (net.Conn, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	c.gate.Lock()
	if c.closed.Load() {
		c.gate.Unlock()
		return nil, net.ErrClosed
	}
	c.pending.Add(1)
	c.gate.Unlock()
	ctx, cancel := context.WithCancel(ctx)
	stop := context.AfterFunc(c.lifetime, cancel)
	defer func() { stop(); cancel() }()
	type result struct {
		conn net.Conn
		err  error
	}
	done := make(chan result)
	go func() {
		defer c.pending.Done()
		conn, err := c.Client.DialContext(ctx, addr)
		if err != nil && conn != nil {
			_ = conn.Close()
			conn = nil
		}
		select {
		case done <- result{conn, err}:
		case <-ctx.Done():
			if conn != nil {
				_ = conn.Close()
			}
		}
	}()
	select {
	case r := <-done:
		if c.closed.Load() || ctx.Err() != nil {
			if r.conn != nil {
				_ = r.conn.Close()
			}
			if c.closed.Load() {
				return nil, net.ErrClosed
			}
			return nil, ctx.Err()
		}
		if early, ok := r.conn.(interface{ NeedHandshake() bool }); ok && early.NeedHandshake() {
			return &mieruEarlyConn{Conn: r.conn}, nil
		}
		return r.conn, r.err
	case <-ctx.Done():
		if c.closed.Load() {
			return nil, net.ErrClosed
		}
		return nil, ctx.Err()
	}
}

// The upstream NO_WAIT connection waits for its first Write before Read and
// clears the read deadline when that handshake completes. A server-first
// protocol must be able to start the handshake with no application payload.
type mieruEarlyConn struct {
	net.Conn
	once         sync.Once
	err          error
	mu           sync.Mutex
	readDeadline time.Time
}

func (c *mieruEarlyConn) SetReadDeadline(t time.Time) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.readDeadline = t
	return c.Conn.SetReadDeadline(t)
}

func (c *mieruEarlyConn) SetDeadline(t time.Time) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.readDeadline = t
	return c.Conn.SetDeadline(t)
}

func (c *mieruEarlyConn) handshake(b []byte) (n int, first bool) {
	c.once.Do(func() {
		first = true
		n, c.err = c.Conn.Write(b)
		c.mu.Lock()
		_ = c.Conn.SetReadDeadline(c.readDeadline)
		c.mu.Unlock()
	})
	return
}

func (c *mieruEarlyConn) Read(b []byte) (int, error) {
	c.handshake(nil)
	if c.err != nil {
		return 0, c.err
	}
	return c.Conn.Read(b)
}
func (c *mieruEarlyConn) Write(b []byte) (int, error) {
	n, first := c.handshake(b)
	if first || c.err != nil {
		return n, c.err
	}
	return c.Conn.Write(b)
}

func (m *MieruBridge) ListenPacketContext(ctx context.Context, metadata *C.Metadata) (C.PacketConn, error) {
	if m.session.closed.Load() {
		return nil, net.ErrClosed
	}
	return m.Mieru.ListenPacketContext(ctx, metadata)
}

func (m *MieruBridge) Close() error {
	m.session.gate.Lock()
	m.session.closed.Store(true)
	m.session.cancel()
	m.session.gate.Unlock()
	m.session.pending.Wait()
	return m.Mieru.Close()
}
