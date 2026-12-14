package constant

import (
	"os"
	"path/filepath"
	"slices"
	"sync"

	"github.com/sagernet/sing/common/rw"
)

const dirName = "sing-box"

var resourcePaths []string
var resourcePathsMu sync.RWMutex

func AddResourcePath(dir string) {
	if dir == "" {
		return
	}
	resourcePathsMu.Lock()
	defer resourcePathsMu.Unlock()
	if !slices.Contains(resourcePaths, dir) {
		resourcePaths = append(resourcePaths, dir)
	}
}

func FindPath(name string) (string, bool) {
	name = os.ExpandEnv(name)
	if rw.IsFile(name) {
		return name, true
	}
	resourcePathsMu.RLock()
	paths := resourcePaths
	resourcePathsMu.RUnlock()
	for _, dir := range paths {
		if path := filepath.Join(dir, dirName, name); rw.IsFile(path) {
			return path, true
		}
		if path := filepath.Join(dir, name); rw.IsFile(path) {
			return path, true
		}
	}
	return name, false
}

func init() {
	resourcePaths = append(resourcePaths, ".")
	if home := os.Getenv("HOME"); home != "" {
		resourcePaths = append(resourcePaths, home)
	}
	if userConfigDir, err := os.UserConfigDir(); err == nil {
		resourcePaths = append(resourcePaths, userConfigDir)
	}
	if userCacheDir, err := os.UserCacheDir(); err == nil {
		resourcePaths = append(resourcePaths, userCacheDir)
	}
}
