package route

import (
	"context"
	"io"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing/common/logger"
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
