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
	defer c.runLock.Release(1)
	if c.clientConn != nil {
		return c.clientConn, c.quicConn, nil
	}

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
	tr := &http3.Transport{}
	clientConn := tr.NewClientConn(quicConn)
	c.transport = tr
	c.clientConn = clientConn
	c.quicConn = quicConn
	return clientConn, quicConn, nil
}

func (c *L4Client) DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	clientConn, quicConn, err := c.dialConn(ctx)
	if err != nil {
		return nil, err
	}
	stream, err := clientConn.OpenRequestStream(ctx)
	if err != nil {
		_ = c.closeConn(clientConn) // close underlay connection if we failed to open a stream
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
		if ctx.Err() == nil || clientConn.Context().Err() != nil {
			_ = c.closeConn(clientConn)
		}
		return nil, err
	}
	response, err := stream.ReadResponse()
	if err != nil {
		closeStream()
		if ctx.Err() == nil || clientConn.Context().Err() != nil {
			_ = c.closeConn(clientConn)
		}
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
