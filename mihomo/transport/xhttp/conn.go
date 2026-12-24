package xhttp

import (
	"errors"
	"io"
	"sync"
	"time"

	"github.com/metacubex/mihomo/common/httputils"
)

type Conn struct {
	writer  io.WriteCloser
	reader  io.ReadCloser
	onClose func()
	httputils.NetAddr

	// deadlines (kept for structural compatibility; non-destructive deadline handling
	// is delegated via NeedAdditionalReadDeadline).
	deadlineMu sync.Mutex
	deadline   *time.Timer
	closed     bool

	closeOnce sync.Once
	closeErr  error
}

func (c *Conn) Write(b []byte) (int, error) {
	return c.writer.Write(b)
}

func (c *Conn) Read(b []byte) (int, error) {
	return c.reader.Read(b)
}

func (c *Conn) Close() error {
	c.closeOnce.Do(func() {
		c.deadlineMu.Lock()
		c.closed = true
		if c.deadline != nil {
			c.deadline.Stop()
			c.deadline = nil
		}
		c.deadlineMu.Unlock()

		var err, err2 error
		if c.writer != nil {
			err = c.writer.Close()
		}
		if c.reader != nil {
			err2 = c.reader.Close()
		}
		if c.onClose != nil {
			c.onClose()
		}
		c.closeErr = errors.Join(err, err2)
	})
	return c.closeErr
}

// Deadline setters are best-effort no-ops on streaming HTTP XHTTP bodies: returning
// EINVAL breaks standard net/http and mux stacks, whereas callers that
// respect NeedAdditionalReadDeadline manage stream timeouts via context/cancel.
func (c *Conn) SetReadDeadline(t time.Time) error  { return nil }
func (c *Conn) SetWriteDeadline(t time.Time) error { return nil }
func (c *Conn) SetDeadline(t time.Time) error      { return nil }

func (c *Conn) NeedAdditionalReadDeadline() bool {
	return true
}
