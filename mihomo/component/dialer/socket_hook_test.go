package dialer

import (
	"context"
	"net/netip"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
)

func TestDefaultSocketHookFallbackAndAtomicOverride(t *testing.T) {
	origLegacy := DefaultSocketHook
	origAtomic := defaultSocketHook.Load()
	t.Cleanup(func() {
		DefaultSocketHook = origLegacy
		defaultSocketHook.Store(origAtomic)
	})

	DefaultSocketHook = nil
	SetDefaultSocketHook(nil)
	if got := GetDefaultSocketHook(); got != nil {
		t.Fatal("expected nil hook when both atomic and legacy hooks are unset")
	}

	var legacyCalls, atomicCalls atomic.Int32
	DefaultSocketHook = func(network, address string, conn syscall.RawConn) error {
		legacyCalls.Add(1)
		return nil
	}
	if err := GetDefaultSocketHook()("tcp", "127.0.0.1:80", nil); err != nil {
		t.Fatalf("legacy hook call failed: %v", err)
	}
	if legacyCalls.Load() != 1 {
		t.Fatalf("legacyCalls = %d, want 1", legacyCalls.Load())
	}

	SetDefaultSocketHook(func(network, address string, conn syscall.RawConn) error {
		atomicCalls.Add(1)
		return nil
	})
	if err := GetDefaultSocketHook()("tcp", "127.0.0.1:80", nil); err != nil {
		t.Fatalf("atomic hook call failed: %v", err)
	}
	if atomicCalls.Load() != 1 || legacyCalls.Load() != 1 {
		t.Fatalf("atomicCalls=%d legacyCalls=%d, want 1 and 1", atomicCalls.Load(), legacyCalls.Load())
	}

	// Clearing atomic override restores fallback to legacy DefaultSocketHook.
	SetDefaultSocketHook(nil)
	if err := GetDefaultSocketHook()("tcp", "127.0.0.1:80", nil); err != nil {
		t.Fatalf("restored legacy hook call failed: %v", err)
	}
	if legacyCalls.Load() != 2 {
		t.Fatalf("legacyCalls = %d, want 2", legacyCalls.Load())
	}
}

func TestDefaultSocketHookConcurrentRaceFree(t *testing.T) {
	origLegacy := DefaultSocketHook
	origAtomic := defaultSocketHook.Load()
	t.Cleanup(func() {
		DefaultSocketHook = origLegacy
		defaultSocketHook.Store(origAtomic)
	})

	DefaultSocketHook = nil
	SetDefaultSocketHook(nil)

	var invoked atomic.Int64
	hook := func(network, address string, conn syscall.RawConn) error {
		invoked.Add(1)
		return nil
	}

	var wg sync.WaitGroup
	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < 200; j++ {
				if j%2 == 0 {
					SetDefaultSocketHook(hook)
				} else {
					SetDefaultSocketHook(nil)
				}
			}
		}()
	}
	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			icmpCtrl := ICMPControl(netip.MustParseAddr("127.0.0.1"))
			for j := 0; j < 200; j++ {
				if h := GetDefaultSocketHook(); h != nil {
					_ = h("tcp", "127.0.0.1:80", nil)
				}
				_ = icmpCtrl("ip4:icmp", "127.0.0.1", nil)
			}
		}()
	}
	wg.Wait()
}

func TestDialerListenAndDialUseAtomicSocketHook(t *testing.T) {
	origLegacy := DefaultSocketHook
	origAtomic := defaultSocketHook.Load()
	t.Cleanup(func() {
		DefaultSocketHook = origLegacy
		defaultSocketHook.Store(origAtomic)
	})

	DefaultSocketHook = nil
	var calls atomic.Int32
	SetDefaultSocketHook(func(network, address string, conn syscall.RawConn) error {
		calls.Add(1)
		return nil
	})

	ln, err := Listen(context.Background(), "tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("Listen: %v", err)
	}
	defer ln.Close()

	accepted := make(chan struct{})
	go func() {
		defer close(accepted)
		if c, err := ln.Accept(); err == nil {
			_ = c.Close()
		}
	}()

	conn, err := DialContext(context.Background(), "tcp4", ln.Addr().String())
	if err != nil {
		t.Fatalf("DialContext: %v", err)
	}
	_ = conn.Close()
	<-accepted

	if got := calls.Load(); got < 2 {
		t.Fatalf("expected atomic socket hook to be invoked for both Listen and Dial, got %d calls", got)
	}
}
