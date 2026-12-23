package outbound

import (
	"context"
	"errors"
	"fmt"
	"net"
	"strings"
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
	session := &mieruBridgeClient{Client: &sessionClient{Client: m.client}, resolver: option.Resolver, lifetime: lifetime, cancel: cancel}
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

// A late underlay must not be registered after Stop. Detach cancelled
// callers while retaining ownership until the mux finishes creating it.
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
	once          sync.Once
	err           error
	localClosed   atomic.Bool
	deadlineFired atomic.Bool
	mu            sync.Mutex
	readDeadline  time.Time
	request       []byte
	report        func(error)
	timer         *time.Timer
	abort         context.CancelFunc
}

func (c *mieruEarlyConn) Close() error {
	c.localClosed.Store(true)
	c.mu.Lock()
	if c.timer != nil {
		c.timer.Stop()
		c.timer = nil
	}
	abort := c.abort
	c.mu.Unlock()
	if abort != nil {
		abort()
	}
	return c.Conn.Close()
}

func (c *mieruEarlyConn) SetReadDeadline(t time.Time) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.updateDeadline(t)
	return c.Conn.SetReadDeadline(t)
}

func (c *mieruEarlyConn) SetDeadline(t time.Time) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.updateDeadline(t)
	return c.Conn.SetDeadline(t)
}

// Session.Read does not resample an updated deadline during a blocking read.
func (c *mieruEarlyConn) updateDeadline(t time.Time) {
	c.readDeadline = t
	if c.timer != nil {
		c.timer.Stop()
		c.timer = nil
	}
	if c.abort == nil || t.IsZero() {
		return
	}
	if !t.After(time.Now()) {
		c.deadlineFired.Store(true)
		c.abort()
		return
	}
	c.timer = time.AfterFunc(time.Until(t), func() {
		c.mu.Lock()
		defer c.mu.Unlock()
		if c.abort != nil && c.readDeadline.Equal(t) {
			c.deadlineFired.Store(true)
			c.abort()
		}
	})
}

func (c *mieruEarlyConn) handshake(b []byte) (n int, first bool) {
	c.once.Do(func() {
		first = true
		if c.localClosed.Load() {
			c.err = net.ErrClosed
			c.report = nil
			c.request = nil
			return
		}
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		c.mu.Lock()
		c.abort = cancel
		if c.localClosed.Load() {
			cancel()
		} else {
			c.updateDeadline(c.readDeadline)
		}
		c.mu.Unlock()
		c.err = exchangeMieruReply(ctx, c.Conn, append(c.request, b...))
		c.mu.Lock()
		// Re-read localClosed and deadlineFired under the lock after abort/timer are
		// detached so a concurrent Close() cannot race between snapshot and report,
		// and every deadline expiry deterministically maps to ErrMieruHandshakeFailure
		// regardless of whether the underlying Conn returned "TIMEOUT", "i/o timeout",
		// or ctx.Err() was context.Canceled from our own timer abort.
		localClosed := c.localClosed.Load()
		deadlineFired := c.deadlineFired.Load()
		c.abort = nil
		if c.timer != nil {
			c.timer.Stop()
			c.timer = nil
		}
		if localClosed {
			c.err = net.ErrClosed
		} else if deadlineFired {
			c.err = fmt.Errorf("failed to read socks5 connection response from the server: %w: %w", ErrMieruHandshakeFailure, context.DeadlineExceeded)
		} else if isMieruTimeoutErr(c.err) {
			c.err = fmt.Errorf("failed to read socks5 connection response from the server: %w: %w", ErrMieruHandshakeFailure, context.DeadlineExceeded)
		}
		if !localClosed {
			_ = c.Conn.SetReadDeadline(c.readDeadline)
		}
		c.mu.Unlock()
		if c.report != nil {
			if !localClosed || c.err == nil {
				c.report(c.err)
			}
			c.report = nil
		}
		c.request = nil
		if c.err == nil {
			n = len(b)
		} else {
			_ = c.Conn.Close()
		}
	})
	return
}

func isMieruTimeoutErr(err error) bool {
	if err == nil {
		return false
	}
	var ne net.Error
	if errors.As(err, &ne) && ne.Timeout() {
		return true
	}
	msg := strings.ToLower(err.Error())
	return strings.HasSuffix(msg, "timeout")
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
