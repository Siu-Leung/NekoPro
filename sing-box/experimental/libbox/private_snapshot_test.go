package libbox

import (
	"os"
	"path/filepath"
	"testing"
)

func TestPrivateSnapshotReplacesExistingFile(t *testing.T) {
	path := filepath.Join(t.TempDir(), "snapshot")
	if err := os.WriteFile(path, []byte("old"), 0644); err != nil {
		t.Fatal(err)
	}
	writePrivateSnapshot(path, []byte("new"))
	content, err := os.ReadFile(path)
	if err != nil || string(content) != "new" {
		t.Fatal(err, string(content))
	}
	info, err := os.Stat(path)
	if err != nil || info.Mode().Perm()&0077 != 0 {
		t.Fatal("invalid snapshot mode", err)
	}
}
