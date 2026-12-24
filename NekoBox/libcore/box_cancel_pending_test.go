package libcore

import (
	"context"
	"testing"
)

// TestCancelPendingOperationsSignalsWithoutWaiting verifies that cancellation can run while the
// worker owns the lifecycle mutex and Close is not yet able to perform destruction.
func TestCancelPendingOperationsSignalsWithoutWaiting(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	instance := &BoxInstance{ctx: ctx, cancel: cancel}
	instance.access.Lock()
	defer instance.access.Unlock()
	instance.CancelPendingOperations()
	instance.CancelPendingOperations()
	if ctx.Err() != context.Canceled {
		t.Fatalf("context status = %v, want canceled", ctx.Err())
	}
}
