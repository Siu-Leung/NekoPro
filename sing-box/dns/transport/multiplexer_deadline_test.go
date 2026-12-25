package transport

import (
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// Concurrent refreshDeadline calls must never resurrect a stale (longer)
// keepalive timeout after updateKeepalive shortens or disables keepalive.
func TestRefreshDeadlineDoesNotResurrectStaleKeepalive(t *testing.T) {
	for range 64 {
		conn := &multiplexConn{}
		conn.keepaliveTimeout.Store(int64(defaultTCPKeepaliveTimeout))
		conn.expiresAt.Store(monotonicNow() + int64(defaultTCPKeepaliveTimeout))

		var stop atomic.Bool
		var wg sync.WaitGroup
		for range 4 {
			wg.Add(1)
			go func() {
				defer wg.Done()
				for !stop.Load() {
					conn.refreshDeadline()
				}
			}()
		}

		conn.updateKeepalive(200 * time.Millisecond)
		for range 32 {
			remaining := time.Duration(conn.expiresAt.Load() - monotonicNow())
			if remaining > 500*time.Millisecond {
				stop.Store(true)
				wg.Wait()
				t.Fatalf("stale keepalive resurrected after shorten: remaining=%v, want <= 200ms", remaining)
			}
			time.Sleep(time.Millisecond)
		}

		conn.updateKeepalive(0)
		for range 32 {
			if got := conn.expiresAt.Load(); got != -1 {
				stop.Store(true)
				wg.Wait()
				t.Fatalf("disabled keepalive resurrected: expiresAt=%d, want -1", got)
			}
		}

		stop.Store(true)
		wg.Wait()
	}
}

func TestRefreshDeadlineExtendsAndRespectsDisabled(t *testing.T) {
	tests := []struct {
		name      string
		timeout   time.Duration
		expiresAt int64
		wantAlive bool
		wantKeep  bool
	}{
		{name: "extends live deadline", timeout: time.Minute, expiresAt: 1, wantAlive: true},
		{name: "disabled stays disabled", timeout: time.Minute, expiresAt: -1, wantAlive: false, wantKeep: true},
		{name: "zero timeout leaves deadline", timeout: 0, expiresAt: 1, wantAlive: false, wantKeep: true},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			conn := &multiplexConn{}
			conn.keepaliveTimeout.Store(int64(tt.timeout))
			conn.expiresAt.Store(tt.expiresAt)
			conn.refreshDeadline()
			if tt.wantKeep && conn.expiresAt.Load() != tt.expiresAt {
				t.Fatalf("expiresAt changed to %d", conn.expiresAt.Load())
			}
			if got := conn.isAlive(); got != tt.wantAlive {
				t.Fatalf("isAlive = %v, want %v", got, tt.wantAlive)
			}
		})
	}
}
