package libcore

import (
	"crypto/x509"
	"log"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"

	mihomoCA "github.com/metacubex/mihomo/component/ca"
)

var (
	customCertMu        sync.RWMutex
	baseSystemRootsOnce sync.Once
	baseSystemRoots     *x509.CertPool
	customRootPool      *x509.CertPool
	customCertPEM       string
	customCertGen       atomic.Uint64
)

func cloneBaseSystemRoots() *x509.CertPool {
	baseSystemRootsOnce.Do(func() {
		roots, err := x509.SystemCertPool()
		if err != nil || roots == nil {
			baseSystemRoots = x509.NewCertPool()
			return
		}
		baseSystemRoots = roots.Clone()
	})
	if baseSystemRoots == nil {
		return x509.NewCertPool()
	}
	return baseSystemRoots.Clone()
}

func currentRootCAs() *x509.CertPool {
	customCertMu.RLock()
	pool := customRootPool
	customCertMu.RUnlock()
	if pool != nil {
		return pool
	}
	return nil
}

func currentCustomCAGen() uint64 {
	return customCertGen.Load()
}

func currentCustomCAPEM() string {
	customCertMu.RLock()
	pem := customCertPEM
	customCertMu.RUnlock()
	return pem
}

func updateRootCACerts(pem []byte) {
	_ = UpdateRootCACerts(pem)
}

// UpdateRootCACerts appends PEM-encoded certificates onto a fresh clone of the
// unmodified system root pool (without mutating crypto/x509 internals via
// go:linkname), or resets back to the unmodified system root pool when pem is empty.
func UpdateRootCACerts(pem []byte) bool {
	customCertMu.Lock()
	defer customCertMu.Unlock()

	return replaceRootsLocked(pem)
}

// Android keeps independent Go runtimes in the UI and VPN processes.
// Compare contents so same-size atomic replacements are visible too.
func syncRootCACertsFromDisk() {
	if internalAssetsPath == "" {
		return
	}
	customCertMu.Lock()
	defer customCertMu.Unlock()
	pem, err := os.ReadFile(filepath.Join(internalAssetsPath, "ca.pem"))
	if err != nil {
		if !os.IsNotExist(err) {
			log.Println("cannot read internal ca.pem:", err)
			return
		}
		pem = nil
	}
	if string(pem) != customCertPEM && !replaceRootsLocked(pem) {
		replaceRootsLocked(nil)
	}
}

func replaceRootsLocked(pem []byte) bool {
	roots := cloneBaseSystemRoots()
	if len(pem) == 0 {
		customRootPool = nil
		customCertPEM = ""
		customCertGen.Add(1)
		_ = mihomoCA.ReplaceCustomCertificates(nil)
		log.Println("system root CAs restored")
		return true
	}
	if !roots.AppendCertsFromPEM(pem) {
		log.Println("failed to append certificates from pem")
		return false
	}
	if err := mihomoCA.ReplaceCustomCertificates(pem); err != nil {
		log.Println("failed to load internal ca.pem into mihomo CA pool:", err)
		return false
	}
	customRootPool = roots
	customCertPEM = string(pem)
	customCertGen.Add(1)
	log.Println("internal ca.pem was loaded")
	return true
}
