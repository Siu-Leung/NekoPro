//go:build !windows

package syscallw

import (
	"os"
	"path/filepath"
	"testing"
)

func TestFlockLockAndUnlock(t *testing.T) {
	path := filepath.Join(t.TempDir(), "test.lock")
	f1, err := os.OpenFile(path, os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		t.Fatal(err)
	}
	defer f1.Close()

	if err := Flock(int(f1.Fd()), LOCK_EX); err != nil {
		t.Fatalf("Flock(LOCK_EX) failed: %v", err)
	}
	if err := Flock(int(f1.Fd()), LOCK_UN); err != nil {
		t.Fatalf("Flock(LOCK_UN) failed: %v", err)
	}
}
