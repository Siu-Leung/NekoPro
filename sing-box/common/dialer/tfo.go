package dialer

import (
	"context"
	"io"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/sing-box/common/listener"
	"github.com/sagernet/sing/common"
	"github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	"github.com/database64128/tfo-go/v2"
)

type slowOpenConn struct {
	dialer      *tfo.Dialer
	ctx         context.Context
	netns       string
	network     string
	destination M.Socksaddr
	conn        atomic.Pointer[net.TCPConn]
	closeOnce   sync.Once

	// stateAccess protects everything below and serializes deadline changes
	// with publication of the underlying TCP connection.
	stateAccess   sync.Mutex
	changed       chan struct{}
	readDeadline  time.Time
	writeDeadline time.Time
	dialCancel    context.CancelCauseFunc
	writeTimer    *time.Timer
	closed        bool
	err           error
}

func DialSlowContext(dialer *tfo.Dialer, ctx context.Context, netns string, network string, destination M.Socksaddr) (net.Conn, error) {
	if dialer.DisableTFO || N.NetworkName(network) != N.NetworkTCP {
		switch N.NetworkName(network) {
		case N.NetworkTCP, N.NetworkUDP:
			return dialer.Dialer.DialContext(ctx, network, destination.String())
		default:
			return dialer.Dialer.DialContext(ctx, network, destination.AddrString())
		}
	}
	return &slowOpenConn{
		dialer:      dialer,
		ctx:         context.WithoutCancel(ctx),
		netns:       netns,
		network:     network,
		destination: destination,
		changed:     make(chan struct{}),
	}, nil
}

// notifyLocked wakes operations waiting for a connection or a deadline change.
func (c *slowOpenConn) notifyLocked() {
	close(c.changed)
	c.changed = make(chan struct{})
}

func deadlineExpired(t time.Time) bool {
	return !t.IsZero() && !time.Now().Before(t)
}

func waitForSlowOpenChange(changed <-chan struct{}, deadline time.Time) {
	if deadline.IsZero() {
		<-changed
		return
	}
	timer := time.NewTimer(time.Until(deadline))
	defer timer.Stop()
	select {
	case <-changed:
	case <-timer.C:
	}
}

func (c *slowOpenConn) awaitConn() (*net.TCPConn, error) {
	for {
		if conn := c.conn.Load(); conn != nil {
			return conn, nil
		}
		c.stateAccess.Lock()
		conn, closed, err := c.conn.Load(), c.closed, c.err
		changed, deadline := c.changed, c.readDeadline
		expired := deadlineExpired(deadline)
		c.stateAccess.Unlock()
		switch {
		case conn != nil:
			return conn, nil
		case closed:
			return nil, net.ErrClosed
		case err != nil:
			return nil, err
		case expired:
			return nil, os.ErrDeadlineExceeded
		}
		waitForSlowOpenChange(changed, deadline)
	}
}

func (c *slowOpenConn) Read(b []byte) (n int, err error) {
	conn, err := c.awaitConn()
	if err != nil {
		return 0, err
	}
	return conn.Read(b)
}

func (c *slowOpenConn) Write(b []byte) (n int, err error) {
	for {
		if conn := c.conn.Load(); conn != nil {
			return conn.Write(b)
		}
		c.stateAccess.Lock()
		if conn := c.conn.Load(); conn != nil {
			c.stateAccess.Unlock()
			return conn.Write(b)
		}
		if c.closed {
			c.stateAccess.Unlock()
			return 0, net.ErrClosed
		}
		if c.err != nil {
			err := c.err
			c.stateAccess.Unlock()
			return 0, err
		}
		changed, deadline := c.changed, c.writeDeadline
		if deadlineExpired(deadline) {
			c.stateAccess.Unlock()
			return 0, os.ErrDeadlineExceeded
		}
		if c.dialCancel == nil {
			ctx, cancel := context.WithCancelCause(c.ctx)
			c.dialCancel = cancel
			c.updateWriteTimerLocked()
			c.stateAccess.Unlock()
			return c.firstWrite(ctx, b)
		}
		c.stateAccess.Unlock()
		waitForSlowOpenChange(changed, deadline)
	}
}

func (c *slowOpenConn) firstWrite(ctx context.Context, b []byte) (int, error) {
	conn, err := listener.ListenNetworkNamespace[net.Conn](ctx, c.netns, func() (net.Conn, error) {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		return c.dialer.DialContext(ctx, c.network, c.destination.String(), b)
	})
	c.stateAccess.Lock()
	defer c.stateAccess.Unlock()
	defer c.notifyLocked()
	cause := context.Cause(ctx)
	c.dialCancel(nil)
	c.dialCancel = nil
	c.updateWriteTimerLocked()
	if c.closed {
		if conn != nil {
			_ = conn.Close()
		}
		return 0, net.ErrClosed
	}
	if err != nil {
		if cause == os.ErrDeadlineExceeded {
			// tfo-go closes the failed socket and does not expose the byte
			// count. Do not replay the payload internally. Refreshing the
			// deadline allows a new explicit write on a new socket.
			return 0, cause
		}
		c.err = err
		return 0, err
	}
	tcpConn := conn.(*net.TCPConn)
	_ = tcpConn.SetReadDeadline(c.readDeadline)
	_ = tcpConn.SetWriteDeadline(c.writeDeadline)
	c.conn.Store(tcpConn)
	return len(b), nil
}

func (c *slowOpenConn) Close() error {
	c.closeOnce.Do(func() {
		c.stateAccess.Lock()
		c.closed = true
		if c.dialCancel != nil {
			c.dialCancel(net.ErrClosed)
		}
		c.notifyLocked()
		conn := c.conn.Load()
		c.stateAccess.Unlock()
		if conn != nil {
			_ = conn.Close()
		}
	})
	return nil
}

func (c *slowOpenConn) LocalAddr() net.Addr {
	conn := c.conn.Load()
	if conn == nil {
		return M.Socksaddr{}
	}
	return conn.LocalAddr()
}

func (c *slowOpenConn) RemoteAddr() net.Addr {
	conn := c.conn.Load()
	if conn == nil {
		return M.Socksaddr{}
	}
	return conn.RemoteAddr()
}

// The TFO dial includes the initial payload write. Use a re-armable timer
// to cancel it, since a context with a fixed deadline cannot be extended.
func (c *slowOpenConn) updateWriteTimerLocked() {
	if c.writeTimer != nil {
		c.writeTimer.Stop()
		c.writeTimer = nil
	}
	if c.dialCancel == nil || c.writeDeadline.IsZero() {
		return
	}
	if deadlineExpired(c.writeDeadline) {
		c.dialCancel(os.ErrDeadlineExceeded)
		return
	}
	deadline := c.writeDeadline
	c.writeTimer = time.AfterFunc(time.Until(deadline), func() {
		c.stateAccess.Lock()
		defer c.stateAccess.Unlock()
		if c.dialCancel != nil && c.writeDeadline == deadline {
			c.dialCancel(os.ErrDeadlineExceeded)
		}
	})
}

func (c *slowOpenConn) SetDeadline(t time.Time) error {
	c.stateAccess.Lock()
	defer c.stateAccess.Unlock()
	if c.closed {
		return net.ErrClosed
	}
	if conn := c.conn.Load(); conn != nil {
		return conn.SetDeadline(t)
	}
	c.readDeadline, c.writeDeadline = t, t
	c.updateWriteTimerLocked()
	c.notifyLocked()
	return nil
}

func (c *slowOpenConn) SetReadDeadline(t time.Time) error {
	c.stateAccess.Lock()
	defer c.stateAccess.Unlock()
	if c.closed {
		return net.ErrClosed
	}
	if conn := c.conn.Load(); conn != nil {
		return conn.SetReadDeadline(t)
	}
	c.readDeadline = t
	c.notifyLocked()
	return nil
}

func (c *slowOpenConn) SetWriteDeadline(t time.Time) error {
	c.stateAccess.Lock()
	defer c.stateAccess.Unlock()
	if c.closed {
		return net.ErrClosed
	}
	if conn := c.conn.Load(); conn != nil {
		return conn.SetWriteDeadline(t)
	}
	c.writeDeadline = t
	c.updateWriteTimerLocked()
	c.notifyLocked()
	return nil
}

func (c *slowOpenConn) Upstream() any {
	return common.PtrOrNil(c.conn.Load())
}

func (c *slowOpenConn) ReaderReplaceable() bool {
	return c.conn.Load() != nil
}

func (c *slowOpenConn) WriterReplaceable() bool {
	return c.conn.Load() != nil
}

func (c *slowOpenConn) NeedHandshake() bool {
	return c.conn.Load() == nil
}

func (c *slowOpenConn) WriteTo(w io.Writer) (n int64, err error) {
	conn, err := c.awaitConn()
	if err != nil {
		return 0, err
	}
	return bufio.Copy(w, conn)
}
