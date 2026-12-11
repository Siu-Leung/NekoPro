package adapter

import (
	"context"
	"errors"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/log"
)

func TestScopeConcurrentCloseWaitsAndPropagatesError(t *testing.T) {
	t.Parallel()
	scope := NewScope(context.Background(), log.NewNOPFactory().Logger())

	sentinel := errors.New("cleanup failure")
	entered := make(chan struct{})
	release := make(chan struct{})
	var calls atomic.Int32

	scope.Add(func() error {
		calls.Add(1)
		close(entered)
		<-release
		return sentinel
	})

	const callers = 5
	errCh := make(chan error, callers)
	var wg sync.WaitGroup
	for range callers {
		wg.Add(1)
		go func() {
			defer wg.Done()
			errCh <- scope.Close()
		}()
	}

	select {
	case <-entered:
	case <-time.After(2 * time.Second):
		t.Fatal("cleanup did not start")
	}

	// No Close() caller may return before the cleanup completes.
	select {
	case err := <-errCh:
		t.Fatalf("concurrent Close() returned early with %v before cleanup finished", err)
	case <-time.After(50 * time.Millisecond):
	}

	close(release)
	wg.Wait()
	close(errCh)

	if got := calls.Load(); got != 1 {
		t.Fatalf("cleanup executed %d times, want 1", got)
	}
	for err := range errCh {
		if !errors.Is(err, sentinel) {
			t.Fatalf("Close() err = %v, want %v", err, sentinel)
		}
	}
}

func TestScopeAddAfterCloseExecutesImmediately(t *testing.T) {
	t.Parallel()
	scope := NewScope(context.Background(), log.NewNOPFactory().Logger())
	if err := scope.Close(); err != nil {
		t.Fatalf("Close(): %v", err)
	}

	var ran atomic.Bool
	scope.Add(func() error {
		ran.Store(true)
		return nil
	})
	if !ran.Load() {
		t.Fatal("expected Scope.Add() after Close() to execute cleanup immediately")
	}

	// Also verify Add() during an in-flight Close() executes immediately without leaking or deadlocking.
	scope2 := NewScope(context.Background(), log.NewNOPFactory().Logger())
	entered := make(chan struct{})
	release := make(chan struct{})
	scope2.Add(func() error {
		close(entered)
		<-release
		return nil
	})
	closeDone := make(chan error, 1)
	go func() {
		closeDone <- scope2.Close()
	}()
	<-entered

	var ranDuringClose atomic.Bool
	scope2.Add(func() error {
		ranDuringClose.Store(true)
		return nil
	})
	if !ranDuringClose.Load() {
		t.Fatal("expected Scope.Add() during Close() to execute cleanup immediately")
	}
	close(release)
	if err := <-closeDone; err != nil {
		t.Fatalf("scope2.Close(): %v", err)
	}
}
