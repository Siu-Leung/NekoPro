package releaseconn

import (
	"io"
	"net"
	"sync/atomic"
	"testing"
	"time"

	N "github.com/sagernet/sing/common/network"
)

type duplexStubConn struct {
	net.Conn
	closeWriteCalls atomic.Int32
	closeCalls      atomic.Int32
}

func (c *duplexStubConn) CloseWrite() error {
	c.closeWriteCalls.Add(1)
	return nil
}

func (c *duplexStubConn) Close() error {
	c.closeCalls.Add(1)
	return c.Conn.Close()
}

type plainStubConn struct {
	net.Conn
	closeCalls atomic.Int32
}

func (c *plainStubConn) Close() error {
	c.closeCalls.Add(1)
	return c.Conn.Close()
}

func TestConnCloseWriteAndReleaseSemantics(t *testing.T) {
	t.Run("forwards CloseWrite and preserves lease until Close", func(t *testing.T) {
		c1, c2 := net.Pipe()
		defer c2.Close()
		stub := &duplexStubConn{Conn: c1}
		var releases atomic.Int32
		wrapped := New(stub, func() { releases.Add(1) })

		wc, ok := N.CastWriter[halfCloser](wrapped)
		if !ok {
			t.Fatal("expected wrapped conn to satisfy N.WriteCloser")
		}
		if err := wc.CloseWrite(); err != nil {
			t.Fatalf("CloseWrite: %v", err)
		}
		if stub.closeWriteCalls.Load() != 1 {
			t.Fatalf("closeWriteCalls = %d, want 1", stub.closeWriteCalls.Load())
		}
		if stub.closeCalls.Load() != 0 {
			t.Fatalf("CloseWrite unexpectedly closed upstream (%d)", stub.closeCalls.Load())
		}
		if releases.Load() != 0 {
			t.Fatalf("CloseWrite unexpectedly released lease (%d)", releases.Load())
		}

		// Peer can still send data after client half-closed writes.
		go func() {
			_, _ = io.WriteString(c2, "ok")
		}()
		buf := make([]byte, 2)
		_ = wrapped.SetReadDeadline(time.Now().Add(time.Second))
		if _, err := io.ReadFull(wrapped, buf); err != nil || string(buf) != "ok" {
			t.Fatalf("read after CloseWrite = (%q, %v), want (\"ok\", nil)", string(buf), err)
		}

		if err := wrapped.Close(); err != nil {
			t.Fatalf("first Close: %v", err)
		}
		_ = wrapped.Close()
		if releases.Load() != 1 {
			t.Fatalf("release called %d times, want exactly 1", releases.Load())
		}
	})

	t.Run("non-duplex upstream falls back to full Close and releases once", func(t *testing.T) {
		c1, c2 := net.Pipe()
		defer c2.Close()
		stub := &plainStubConn{Conn: c1}
		var releases atomic.Int32
		wrapped := New(stub, func() { releases.Add(1) })

		if err := wrapped.CloseWrite(); err != nil {
			t.Fatalf("CloseWrite fallback: %v", err)
		}
		if stub.closeCalls.Load() != 1 {
			t.Fatalf("closeCalls = %d, want 1", stub.closeCalls.Load())
		}
		if releases.Load() != 1 {
			t.Fatalf("releases = %d, want 1", releases.Load())
		}
		_ = wrapped.Close()
		if releases.Load() != 1 {
			t.Fatalf("duplicate Close triggered release %d times", releases.Load())
		}
	})

	t.Run("nil release callback is safe", func(t *testing.T) {
		c1, c2 := net.Pipe()
		defer c2.Close()
		wrapped := New(c1, nil)
		if err := wrapped.Close(); err != nil {
			t.Fatalf("Close with nil release: %v", err)
		}
	})
}
