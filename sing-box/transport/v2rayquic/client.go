//go:build with_quic

package v2rayquic

import (
	"context"
	"net"
	"sync"
	"sync/atomic"

	"github.com/sagernet/quic-go"
	"github.com/sagernet/quic-go/http3"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-quic"
	"github.com/sagernet/sing/common"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

var _ adapter.V2RayMultiplexClientTransport = (*Client)(nil)

type Client struct {
	ctx         context.Context
	dialer      N.Dialer
	serverAddr  M.Socksaddr
	tlsConfig   tls.Config
	quicConfig  *quic.Config
	connAccess  sync.Mutex
	resetGen    uint64
	resetCtx    context.Context
	resetCancel context.CancelFunc
	conn        common.TypedValue[*clientConnection]
	rawConn     net.Conn
	closeIdle   atomic.Bool
}

type clientConnection struct {
	*quic.Conn
	access    sync.Mutex
	streams   int
	closed    bool
	closeIdle *atomic.Bool
}

func (c *clientConnection) active() bool {
	c.access.Lock()
	closed := c.closed
	c.access.Unlock()
	return !closed && !common.Done(c.Context())
}

func (c *clientConnection) acquireStream() bool {
	c.access.Lock()
	defer c.access.Unlock()
	if c.closed {
		return false
	}
	c.streams++
	return true
}

func (c *clientConnection) releaseStream(keepSession bool) {
	c.access.Lock()
	c.streams--
	closed := c.closeIdle.Load() && !keepSession && c.streams == 0 && c.markClosedLocked()
	c.access.Unlock()
	if closed {
		c.CloseWithError(0, "")
	}
}

func (c *clientConnection) markClosedLocked() bool {
	if c.closed {
		return false
	}
	c.closed = true
	return true
}

func NewClient(ctx context.Context, dialer N.Dialer, serverAddr M.Socksaddr, options option.V2RayQUICOptions, tlsConfig tls.Config) (adapter.V2RayClientTransport, error) {
	quicConfig := &quic.Config{
		DisablePathMTUDiscovery: !C.IsLinux && !C.IsWindows,
	}
	if len(tlsConfig.NextProtos()) == 0 {
		tlsConfig.SetNextProtos([]string{http3.NextProtoH3})
	}
	return &Client{
		ctx:        ctx,
		dialer:     dialer,
		serverAddr: serverAddr,
		tlsConfig:  tlsConfig,
		quicConfig: quicConfig,
	}, nil
}

func (c *Client) offer(ctx context.Context) (*clientConnection, error) {
	if err := c.ctx.Err(); err != nil {
		return nil, err
	}
	c.connAccess.Lock()
	conn := c.conn.Load()
	if conn != nil && conn.active() {
		c.connAccess.Unlock()
		return conn, nil
	}
	if c.resetCtx == nil {
		c.resetCtx, c.resetCancel = context.WithCancel(context.Background())
	}
	gen := c.resetGen
	resetCtx := c.resetCtx
	c.connAccess.Unlock()

	if err := ctx.Err(); err != nil {
		return nil, err
	}
	dialCtx, cancelDial := context.WithCancel(ctx)
	stopParent := context.AfterFunc(c.ctx, cancelDial)
	stopReset := context.AfterFunc(resetCtx, cancelDial)
	newConn, rawConn, err := c.offerNew(dialCtx)
	stopReset()
	stopParent()
	cancelDial()
	if err != nil {
		if ctxErr := c.ctx.Err(); ctxErr != nil {
			return nil, ctxErr
		}
		if ctxErr := ctx.Err(); ctxErr != nil {
			return nil, ctxErr
		}
		c.connAccess.Lock()
		aborted := c.resetGen != gen
		c.connAccess.Unlock()
		if aborted {
			return nil, net.ErrClosed
		}
		return nil, err
	}

	c.connAccess.Lock()
	if c.resetGen != gen || c.ctx.Err() != nil {
		ctxErr := c.ctx.Err()
		c.connAccess.Unlock()
		newConn.CloseWithError(0, "")
		_ = rawConn.Close()
		if ctxErr != nil {
			return nil, ctxErr
		}
		return nil, net.ErrClosed
	}
	if existing := c.conn.Load(); existing != nil && existing.active() {
		c.connAccess.Unlock()
		newConn.CloseWithError(0, "")
		_ = rawConn.Close()
		return existing, nil
	}
	c.conn.Store(newConn)
	c.rawConn = rawConn
	c.connAccess.Unlock()
	return newConn, nil
}

func (c *Client) offerNew(ctx context.Context) (*clientConnection, net.Conn, error) {
	udpConn, err := c.dialer.DialContext(ctx, "udp", c.serverAddr)
	if err != nil {
		return nil, nil, err
	}
	quicConn, err := qtls.Dial(ctx, udpConn, c.tlsConfig, c.quicConfig)
	if err != nil {
		udpConn.Close()
		return nil, nil, err
	}
	// quic-go does not take ownership of the conn passed to Dial:
	// when the connection ends it only stops reading.
	go func() {
		<-quicConn.Context().Done()
		udpConn.Close()
	}()
	return &clientConnection{Conn: quicConn, closeIdle: &c.closeIdle}, udpConn, nil
}

func (c *Client) DialContext(ctx context.Context) (net.Conn, error) {
	for {
		conn, err := c.offer(ctx)
		if err != nil {
			return nil, err
		}
		if !conn.acquireStream() {
			continue
		}
		stream, err := conn.OpenStreamSync(ctx)
		if err != nil {
			conn.releaseStream(false)
			return nil, err
		}
		keepSession := adapter.KeepSessionFromContext(ctx)
		return &StreamWrapper{Conn: conn.Conn, Stream: stream, onClose: func() { conn.releaseStream(keepSession) }}, nil
	}
}

func (c *Client) MultiplexEnabled() bool {
	return true
}

func (c *Client) SetKeepIdleConnections(keep bool) {
	c.closeIdle.Store(!keep)
	if !keep {
		c.CloseIdleConnections()
	}
}

func (c *Client) CloseIdleConnections() {
	conn := c.conn.Load()
	if conn == nil {
		return
	}
	conn.access.Lock()
	closed := conn.streams == 0 && conn.markClosedLocked()
	conn.access.Unlock()
	if closed {
		conn.CloseWithError(0, "")
	}
}

func (c *Client) Close() error {
	c.connAccess.Lock()
	c.resetGen++
	resetCancel := c.resetCancel
	c.resetCtx = nil
	c.resetCancel = nil
	conn := c.conn.Swap(nil)
	rawConn := c.rawConn
	c.rawConn = nil
	c.connAccess.Unlock()
	if resetCancel != nil {
		resetCancel()
	}
	if conn != nil {
		conn.access.Lock()
		conn.markClosedLocked()
		conn.access.Unlock()
		conn.CloseWithError(0, "")
	}
	if rawConn != nil {
		rawConn.Close()
	}
	return nil
}
