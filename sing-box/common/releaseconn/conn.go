// Package releaseconn wraps outbound connections whose Close must also release
// a pool lease, while keeping the wrapped connection's half-close capability
// visible to the router.
package releaseconn

import (
	"io"
	"net"
	"sync"

	"github.com/sagernet/sing/common"
	N "github.com/sagernet/sing/common/network"
)

var (
	_ N.WriteCloser       = (*Conn)(nil)
	_ common.WithUpstream = (*Conn)(nil)
)

// Conn releases its lease exactly once, on Close. A half-close (CloseWrite) on
// an upstream that supports it keeps the lease held until Close.
type Conn struct {
	net.Conn
	release func()
}

func New(conn net.Conn, release func()) *Conn {
	if release == nil {
		release = func() {}
	}
	return &Conn{Conn: conn, release: sync.OnceFunc(release)}
}

func (c *Conn) Close() error {
	defer c.release()
	return c.Conn.Close()
}

// CloseWrite forwards to the upstream half-close. Upstreams without half-close
// support are fully closed, which is what the router would otherwise do for a
// non-duplex destination.
func (c *Conn) CloseWrite() error {
	return CloseWrite(c.Conn, c.Close)
}

// CloseWrite half-closes upstream if it (or a replaceable writer beneath it)
// implements N.WriteCloser, and otherwise falls back to fullClose.
func CloseWrite(upstream net.Conn, fullClose func() error) error {
	if writeCloser, ok := N.CastWriter[halfCloser](upstream); ok {
		return writeCloser.CloseWrite()
	}
	return fullClose()
}

type halfCloser interface {
	io.Writer
	N.WriteCloser
}

func (c *Conn) Upstream() any {
	return c.Conn
}
