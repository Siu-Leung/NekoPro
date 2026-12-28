package masque

import (
	"context"
	"fmt"
	"net"
	"time"

	"github.com/metacubex/mihomo/common/contextutils"

	"github.com/metacubex/http"
	"github.com/metacubex/quic-go"
	"github.com/metacubex/quic-go/http3"
	"golang.org/x/sync/semaphore"
)

const (
	L4ConnectSNI        = "consumer-masque-proxy.cloudflareclient.com"
	maxDrainingL4Conns  = 8
	maxL4DrainDuration  = 2 * time.Minute
)

type DialQuicFn func(ctx context.Context) (net.PacketConn, *quic.Conn, error)

type L4Client struct {
	dialFn     DialQuicFn
	runLock    *semaphore.Weighted
	runCtx     context.Context
	transport  *http3.Transport
	clientConn *http3.ClientConn
	quicConn   *quic.Conn
	draining   []drainingL4Conn
}

type drainingL4Conn struct {
	clientConn *http3.ClientConn
	transport  *http3.Transport
	drainedAt  time.Time
}

func NewL4Client(runCtx context.Context, dialFn DialQuicFn) *L4Client {
	return &L4Client{
		dialFn:  dialFn,
		runLock: semaphore.NewWeighted(1),
		runCtx:  runCtx,
	}
}

// Close closes the client.
// The caller should cancel runCtx before calling Close
func (c *L4Client) Close() error {
	_ = c.runLock.Acquire(context.Background(), 1)
	conn, tr := c.detachLocked()
	draining := c.draining
	c.draining = nil
	c.runLock.Release(1)
	err := closeL4Conn(conn, tr)
	closeDrainingL4Conns(draining)
	return err
}

// detachLocked removes the cached connection while runLock is held. Close the
// returned resources after releasing runLock, since shutdown can block.
func (c *L4Client) detachLocked() (*http3.ClientConn, *http3.Transport) {
	conn, tr := c.clientConn, c.transport
	c.clientConn, c.quicConn, c.transport = nil, nil, nil
	return conn, tr
}

func (c *L4Client) detachDeadLocked() (*http3.ClientConn, *http3.Transport) {
	if c.clientConn != nil && (c.clientConn.Context().Err() != nil || c.quicConn == nil || c.quicConn.Context().Err() != nil) {
		return c.detachLocked()
	}
	return nil, nil
}

// pruneDrainingLocked detaches finished, expired, or over-capacity draining
// connections while runLock is held. Caller MUST close the returned entries
// after releasing runLock.
func (c *L4Client) pruneDrainingLocked(now time.Time) []drainingL4Conn {
	if len(c.draining) == 0 {
		return nil
	}
	var toClose []drainingL4Conn
	kept := c.draining[:0]
	for _, d := range c.draining {
		alive := d.clientConn != nil && d.clientConn.Context().Err() == nil
		expired := !d.drainedAt.IsZero() && now.Sub(d.drainedAt) >= maxL4DrainDuration
		if alive && !expired {
			kept = append(kept, d)
		} else {
			toClose = append(toClose, d)
		}
	}
	if len(kept) > maxDrainingL4Conns {
		overflow := len(kept) - maxDrainingL4Conns
		toClose = append(toClose, kept[:overflow]...)
		copy(kept, kept[overflow:])
		kept = kept[:maxDrainingL4Conns]
	}
	clear(c.draining[len(kept):])
	c.draining = kept
	return toClose
}

func closeDrainingL4Conns(entries []drainingL4Conn) {
	for _, d := range entries {
		if d.clientConn != nil && d.clientConn.Context().Err() == nil {
			_ = closeL4Conn(d.clientConn, d.transport)
		} else if d.transport != nil {
			_ = d.transport.Close()
		}
	}
}

func closeL4Conn(clientConn *http3.ClientConn, tr *http3.Transport) error {
	var err error
	if clientConn != nil {
		err = clientConn.CloseWithError(0, "client closed")
	}
	if tr != nil {
		_ = tr.Close()
	}
	return err
}

func (c *L4Client) dialConn(ctx context.Context) (*http3.ClientConn, *quic.Conn, error) {
	err := c.runLock.Acquire(ctx, 1)
	if err != nil {
		return nil, nil, err
	}
	pruned := c.pruneDrainingLocked(time.Now())
	stale, staleTransport := c.detachDeadLocked()
	clientConn, cachedQUIC := c.clientConn, c.quicConn
	c.runLock.Release(1)
	closeDrainingL4Conns(pruned)
	_ = closeL4Conn(stale, staleTransport)

	if err = c.runCtx.Err(); err != nil {
		return nil, nil, err
	}
	if clientConn != nil {
		return clientConn, cachedQUIC, nil
	}

	dialCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	stop := contextutils.AfterFunc(c.runCtx, cancel)
	defer stop()

	_, quicConn, err := c.dialFn(dialCtx)
	if err != nil {
		return nil, nil, err
	}

	// A concurrent dial may have populated the cache while we were dialing.
	if err := c.runLock.Acquire(dialCtx, 1); err != nil {
		_ = quicConn.CloseWithError(0, "dial canceled")
		return nil, nil, err
	}
	if c.runCtx.Err() != nil {
		c.runLock.Release(1)
		_ = quicConn.CloseWithError(0, "client closed")
		return nil, nil, net.ErrClosed
	}
	stale, staleTransport = c.detachDeadLocked()
	if c.clientConn != nil {
		clientConn, cachedQUIC = c.clientConn, c.quicConn
		c.runLock.Release(1)
		_ = quicConn.CloseWithError(0, "superseded")
		return clientConn, cachedQUIC, nil
	}
	if err := quicConn.Context().Err(); err != nil {
		c.runLock.Release(1)
		_ = closeL4Conn(stale, staleTransport)
		return nil, nil, context.Cause(quicConn.Context())
	}
	tr := &http3.Transport{}
	clientConn = tr.NewClientConn(quicConn)
	c.transport = tr
	c.clientConn = clientConn
	c.quicConn = quicConn
	c.runLock.Release(1)
	_ = closeL4Conn(stale, staleTransport)
	return clientConn, quicConn, nil
}

func (c *L4Client) cleanUpIfConnDead(clientConn *http3.ClientConn) {
	if clientConn != nil && clientConn.Context().Err() != nil {
		// Only close/evict if this exact clientConn is still the cached one (avoid
		// closing a freshly reconnected clientConn from a stale error path).
		_ = c.closeConnIfCurrent(clientConn)
	}
}

// detachForDrainIfCurrent evicts a still-open HTTP/3 connection (for example after
// receiving GOAWAY while existing streams are still active) without terminating the
// underlying QUIC connection, so in-flight streams can finish while new dials reconnect.
func (c *L4Client) detachForDrainIfCurrent(expected *http3.ClientConn) bool {
	if expected == nil {
		return false
	}
	now := time.Now()
	_ = c.runLock.Acquire(context.Background(), 1)
	pruned := c.pruneDrainingLocked(now)
	if c.clientConn != expected {
		c.runLock.Release(1)
		closeDrainingL4Conns(pruned)
		return false
	}
	conn, tr := c.detachLocked()
	if conn != nil {
		c.draining = append(c.draining, drainingL4Conn{clientConn: conn, transport: tr, drainedAt: now})
		if extra := c.pruneDrainingLocked(now); len(extra) > 0 {
			pruned = append(pruned, extra...)
		}
	}
	c.runLock.Release(1)
	closeDrainingL4Conns(pruned)
	return true
}

func (c *L4Client) closeConnIfCurrent(expected *http3.ClientConn) error {
	_ = c.runLock.Acquire(context.Background(), 1)
	if expected != nil && c.clientConn != expected {
		c.runLock.Release(1)
		return nil
	}
	conn, tr := c.detachLocked()
	c.runLock.Release(1)
	return closeL4Conn(conn, tr)
}

func (c *L4Client) DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	var (
		clientConn *http3.ClientConn
		quicConn   *quic.Conn
		stream     *http3.RequestStream
		err        error
	)
	for attempt := 0; attempt < 2; attempt++ {
		clientConn, quicConn, err = c.dialConn(ctx)
		if err != nil {
			return nil, err
		}
		stream, err = clientConn.OpenRequestStream(ctx)
		if err == nil {
			break
		}
		if ctx.Err() != nil || c.runCtx.Err() != nil {
			// A caller ctx timeout/cancellation must NOT close or evict the shared HTTP/3 connection.
			c.cleanUpIfConnDead(clientConn)
			return nil, err
		}
		if clientConn.Context().Err() != nil {
			_ = c.closeConnIfCurrent(clientConn)
		} else {
			// Connection refused new streams while still open (e.g. HTTP/3 GOAWAY with
			// active streams): detach it for graceful drain and reconnect once.
			c.detachForDrainIfCurrent(clientConn)
		}
	}
	if err != nil {
		return nil, err
	}
	closeStream := func() {
		stream.CancelRead(0)
		stream.CancelWrite(0)
		_ = stream.Close()
	}
	stop := contextutils.AfterFunc(ctx, closeStream)
	defer stop()
	req, err := http.NewRequestWithContext(ctx, http.MethodConnect, "https://"+address, nil)
	if err != nil {
		closeStream()
		return nil, err
	}
	req.Host = address
	if err = stream.SendRequestHeader(req); err != nil {
		closeStream()
		c.cleanUpIfConnDead(clientConn)
		return nil, err
	}
	response, err := stream.ReadResponse()
	if err != nil {
		closeStream()
		c.cleanUpIfConnDead(clientConn)
		return nil, err
	}
	if response.StatusCode < 200 || response.StatusCode > 299 {
		if response.Body != nil {
			_ = response.Body.Close()
		}
		closeStream()
		return nil, fmt.Errorf("CONNECT rejected with status %d", response.StatusCode)
	}
	if !stop() {
		closeStream()
		return nil, ctx.Err()
	}
	return &l4StreamConn{RequestStream: stream, quicConn: quicConn}, nil
}

type l4StreamConn struct {
	*http3.RequestStream
	quicConn *quic.Conn
}

func (c *l4StreamConn) LocalAddr() net.Addr {
	if c.quicConn == nil {
		return nil
	}
	return c.quicConn.LocalAddr()
}

func (c *l4StreamConn) RemoteAddr() net.Addr {
	if c.quicConn == nil {
		return nil
	}
	return c.quicConn.RemoteAddr()
}

func (c *l4StreamConn) Close() error {
	c.RequestStream.CancelRead(0)
	return c.RequestStream.Close()
}
