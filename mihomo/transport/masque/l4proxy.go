package masque

import (
	"context"
	"fmt"
	"net"

	"github.com/metacubex/mihomo/common/contextutils"

	"github.com/metacubex/http"
	"github.com/metacubex/quic-go"
	"github.com/metacubex/quic-go/http3"
	"golang.org/x/sync/semaphore"
)

const (
	L4ConnectSNI = "consumer-masque-proxy.cloudflareclient.com"
)

type DialQuicFn func(ctx context.Context) (net.PacketConn, *quic.Conn, error)

type L4Client struct {
	dialFn     DialQuicFn
	runLock    *semaphore.Weighted
	runCtx     context.Context
	transport  *http3.Transport
	clientConn *http3.ClientConn
	quicConn   *quic.Conn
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
	return c.closeConn(nil)
}

func (c *L4Client) closeConn(clientConn *http3.ClientConn) error {
	_ = c.runLock.Acquire(context.Background(), 1) // background context never returns error
	var tr *http3.Transport
	if clientConn == nil {
		clientConn = c.clientConn
	}
	if c.clientConn == clientConn {
		tr = c.transport
		c.transport = nil
		c.clientConn = nil
		c.quicConn = nil
	}
	c.runLock.Release(1)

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
	if c.clientConn != nil && (c.clientConn.Context().Err() != nil || c.quicConn == nil || c.quicConn.Context().Err() != nil) {
		// Stale cached client connection (server GOAWAY / idle timeout): drop it under
		// the lock before establishing a fresh underlay connection.
		_ = c.closeConn(c.clientConn)
	}
	if c.clientConn != nil {
		clientConn, quicConn := c.clientConn, c.quicConn
		c.runLock.Release(1)
		return clientConn, quicConn, nil
	}
	c.runLock.Release(1)

	if err = c.runCtx.Err(); err != nil {
		return nil, nil, err
	}

	dialCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	stop := contextutils.AfterFunc(c.runCtx, cancel)
	defer stop()

	_, quicConn, err := c.dialFn(dialCtx)
	if err != nil {
		return nil, nil, err
	}

	// Publish the new clientConn under runLock and double-check another racer or
	// concurrent Close() did not already populate/close it in the meantime.
	_ = c.runLock.Acquire(context.Background(), 1)
	if c.clientConn != nil {
		existing := c.clientConn
		existingQuic := c.quicConn
		c.runLock.Release(1)
		_ = quicConn.CloseWithError(0, "superseded")
		return existing, existingQuic, nil
	}
	if c.runCtx.Err() != nil {
		c.runLock.Release(1)
		_ = quicConn.CloseWithError(0, "client closed")
		return nil, nil, net.ErrClosed
	}
	tr := &http3.Transport{}
	clientConn := tr.NewClientConn(quicConn)
	c.transport = tr
	c.clientConn = clientConn
	c.quicConn = quicConn
	c.runLock.Release(1)
	return clientConn, quicConn, nil
}

func (c *L4Client) cleanUpIfConnDead(clientConn *http3.ClientConn) {
	if clientConn != nil && clientConn.Context().Err() != nil {
		// Only close/evict if this exact clientConn is still the cached one (avoid
		// closing a freshly reconnected clientConn from a stale error path).
		_ = c.closeConnIfCurrent(clientConn)
	}
}

func (c *L4Client) closeConnIfCurrent(expected *http3.ClientConn) error {
	_ = c.runLock.Acquire(context.Background(), 1)
	if c.clientConn != expected {
		c.runLock.Release(1)
		return nil
	}
	c.runLock.Release(1)
	return c.closeConn(expected)
}

func (c *L4Client) DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	clientConn, quicConn, err := c.dialConn(ctx)
	if err != nil {
		return nil, err
	}
	stream, err := clientConn.OpenRequestStream(ctx)
	if err != nil {
		// A caller ctx timeout/cancellation or single-stream refusal must NOT close
		// the shared HTTP/3 connection; only evict it if the underlay itself died.
		c.cleanUpIfConnDead(clientConn)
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
