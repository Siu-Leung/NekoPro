package route

import (
	"context"
	"errors"
	"io"
	"net"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
)

type panicBehaviorConn struct {
	panicOnRead          bool
	panicAfterCloseCount int32
	readGate             <-chan struct{}
	closeCalls           atomic.Int32
}

func (c *panicBehaviorConn) Read(b []byte) (int, error) {
	if c.readGate != nil {
		<-c.readGate
	}
	if c.panicOnRead {
		panic("simulated read panic")
	}
	return 0, io.EOF
}

func (c *panicBehaviorConn) Write(b []byte) (int, error) {
	return len(b), nil
}

func (c *panicBehaviorConn) Close() error {
	callNum := c.closeCalls.Add(1)
	if c.panicAfterCloseCount > 0 && callNum >= c.panicAfterCloseCount {
		panic("simulated close panic")
	}
	return nil
}

func (c *panicBehaviorConn) LocalAddr() net.Addr                { return &net.TCPAddr{} }
func (c *panicBehaviorConn) RemoteAddr() net.Addr               { return &net.TCPAddr{} }
func (c *panicBehaviorConn) SetDeadline(t time.Time) error      { return nil }
func (c *panicBehaviorConn) SetReadDeadline(t time.Time) error  { return nil }
func (c *panicBehaviorConn) SetWriteDeadline(t time.Time) error { return nil }

func TestConnectionCopyOnCloseInvokedExactlyOnceAcrossPanics(t *testing.T) {
	cases := []struct {
		name                 string
		uploadPanicRead      bool
		downPanicRead        bool
		panicAfterCloseCount int32
		delayDownload        bool
		wantPanicErr         bool
	}{
		{
			name:         "normal bidirectional completion",
			wantPanicErr: false,
		},
		{
			name:            "first direction panics then second finishes normally",
			uploadPanicRead: true,
			delayDownload:   true,
			wantPanicErr:    true,
		},
		{
			name:          "first direction finishes normally then second panics",
			downPanicRead: true,
			delayDownload: true,
			wantPanicErr:  true,
		},
		{
			name:            "both directions panic concurrently",
			uploadPanicRead: true,
			downPanicRead:   true,
			wantPanicErr:    true,
		},
		{
			name:                 "panic on first Close inside finishConnectionCopy",
			panicAfterCloseCount: 1,
			wantPanicErr:         true,
		},
		{
			name:                 "panic inside second Close after finishConnectionCopy notifyCloseOnce",
			panicAfterCloseCount: 2,
			delayDownload:        true,
			wantPanicErr:         false,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			for iter := 0; iter < 25; iter++ {
				mgr := &ConnectionManager{logger: logger.NOP()}
				var state tcpCopyState

				downGate := make(chan struct{})
				if !tc.delayDownload {
					close(downGate)
				}

				src := &panicBehaviorConn{
					panicOnRead:          tc.uploadPanicRead,
					panicAfterCloseCount: tc.panicAfterCloseCount,
				}
				dst := &panicBehaviorConn{
					panicOnRead:          tc.downPanicRead,
					panicAfterCloseCount: tc.panicAfterCloseCount,
					readGate:             downGate,
				}

				var (
					closeCalls atomic.Int32
					gotErr     error
					errMu      sync.Mutex
				)
				onClose := func(err error) {
					closeCalls.Add(1)
					errMu.Lock()
					gotErr = err
					errMu.Unlock()
				}

				var wg sync.WaitGroup
				wg.Add(2)
				go func() {
					defer wg.Done()
					mgr.connectionCopy(context.Background(), src, dst, false, &state, onClose)
					if tc.delayDownload {
						close(downGate)
					}
				}()
				go func() {
					defer wg.Done()
					mgr.connectionCopy(context.Background(), dst, src, true, &state, onClose)
				}()
				wg.Wait()

				if got := closeCalls.Load(); got != 1 {
					t.Fatalf("iter %d: onClose called %d times, want 1", iter, got)
				}
				errMu.Lock()
				finalErr := gotErr
				errMu.Unlock()
				if tc.wantPanicErr {
					if finalErr == nil || !strings.Contains(finalErr.Error(), "recovered from panic in connectionCopy") {
						t.Fatalf("iter %d: onClose err = %v, want panic error", iter, finalErr)
					}
				}
			}
		})
	}
}

type recordingLogger struct {
	logger.ContextLogger
	errorCount atomic.Int32
	traceCount atomic.Int32
}

func (l *recordingLogger) ErrorContext(ctx context.Context, args ...any) {
	l.errorCount.Add(1)
}

func (l *recordingLogger) TraceContext(ctx context.Context, args ...any) {
	l.traceCount.Add(1)
}

type closeWriteErrConn struct {
	*panicBehaviorConn
	closeWriteErr error
}

func (c *closeWriteErrConn) CloseWrite() error {
	return c.closeWriteErr
}

func TestFinishConnectionCopyTreatsGVisorCloseWriteNotConnectedAsClosed(t *testing.T) {
	gvisorErr := &net.OpError{
		Op:  "close",
		Net: "tcp",
		Err: errors.New("endpoint not connected"),
	}
	if !isClosedCopyError(gvisorErr) {
		t.Fatalf("isClosedCopyError(%v) = false, want true", gvisorErr)
	}

	t.Run("gVisor close endpoint not connected logs at trace", func(t *testing.T) {
		rec := &recordingLogger{ContextLogger: logger.NOP()}
		mgr := &ConnectionManager{logger: rec}
		src := &panicBehaviorConn{}
		dst := &closeWriteErrConn{
			panicBehaviorConn: &panicBehaviorConn{},
			closeWriteErr:     gvisorErr,
		}
		var state tcpCopyState
		mgr.finishConnectionCopy(context.Background(), src, dst, nil, false, &state, nil)
		mgr.finishConnectionCopy(context.Background(), src, dst, nil, true, &state, nil)

		if got := rec.errorCount.Load(); got != 0 {
			t.Fatalf("errorCount = %d, want 0", got)
		}
		if got := rec.traceCount.Load(); got != 2 {
			t.Fatalf("traceCount = %d, want 2", got)
		}
	})

	t.Run("non-close op or real IO error still logs at error", func(t *testing.T) {
		realErrs := []error{
			&net.OpError{Op: "read", Net: "tcp", Err: errors.New("endpoint not connected")},
			&net.OpError{Op: "close", Net: "tcp", Err: errors.New("unexpected transport fault")},
		}
		for _, realErr := range realErrs {
			if isClosedCopyError(realErr) {
				t.Fatalf("isClosedCopyError(%v) = true, want false", realErr)
			}
			rec := &recordingLogger{ContextLogger: logger.NOP()}
			mgr := &ConnectionManager{logger: rec}
			src := &panicBehaviorConn{}
			dst := &closeWriteErrConn{
				panicBehaviorConn: &panicBehaviorConn{},
				closeWriteErr:     realErr,
			}
			var state tcpCopyState
			mgr.finishConnectionCopy(context.Background(), src, dst, nil, true, &state, nil)
			if got := rec.errorCount.Load(); got == 0 {
				t.Fatalf("errorCount = 0 for %v, want > 0", realErr)
			}
		}
	})
}

type handshakeErrorConn struct {
	*panicBehaviorConn
	handshakeErr error
}

func (c *handshakeErrorConn) HandshakeSuccess() error {
	return c.handshakeErr
}

func (c *handshakeErrorConn) HandshakeFailure(err error) error {
	return nil
}

type staticConnDialer struct {
	conn net.Conn
}

func (d *staticConnDialer) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	return d.conn, nil
}

func (d *staticConnDialer) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, os.ErrInvalid
}

func TestNewConnectionAbortedInboundHandshakeLogsAtTrace(t *testing.T) {
	t.Run("ECONNREFUSED and ECONNRESET log at trace and close remote", func(t *testing.T) {
		rec := &recordingLogger{ContextLogger: logger.NOP()}
		mgr := &ConnectionManager{logger: rec}
		for _, hErr := range []error{syscall.ECONNREFUSED, syscall.ECONNRESET, syscall.ECONNABORTED} {
			if !isAbortedInboundHandshakeError(hErr) {
				t.Fatalf("isAbortedInboundHandshakeError(%v) = false, want true", hErr)
			}
			remote := &panicBehaviorConn{}
			inbound := &handshakeErrorConn{
				panicBehaviorConn: &panicBehaviorConn{},
				handshakeErr:      hErr,
			}
			mgr.NewConnection(context.Background(), &staticConnDialer{conn: remote}, inbound, adapter.InboundContext{}, nil)
			if remote.closeCalls.Load() == 0 {
				t.Fatalf("expected remote conn closed for handshake err %v", hErr)
			}
		}
		if got := rec.errorCount.Load(); got != 0 {
			t.Fatalf("errorCount = %d, want 0", got)
		}
		if got := rec.traceCount.Load(); got != 3 {
			t.Fatalf("traceCount = %d, want 3", got)
		}
	})

	t.Run("unexpected handshake error still logs at error", func(t *testing.T) {
		rec := &recordingLogger{ContextLogger: logger.NOP()}
		mgr := &ConnectionManager{logger: rec}
		if isAbortedInboundHandshakeError(os.ErrInvalid) {
			t.Fatalf("isAbortedInboundHandshakeError(os.ErrInvalid) = true, want false")
		}
		remote := &panicBehaviorConn{}
		inbound := &handshakeErrorConn{
			panicBehaviorConn: &panicBehaviorConn{},
			handshakeErr:      os.ErrInvalid,
		}
		mgr.NewConnection(context.Background(), &staticConnDialer{conn: remote}, inbound, adapter.InboundContext{}, nil)
		if got := rec.errorCount.Load(); got != 1 {
			t.Fatalf("errorCount = %d, want 1", got)
		}
		if remote.closeCalls.Load() == 0 {
			t.Fatalf("expected remote conn closed on handshake error")
		}
	})
}
