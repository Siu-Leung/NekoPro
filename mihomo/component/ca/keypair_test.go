package ca

import (
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	C "github.com/metacubex/mihomo/constant"
	"github.com/stretchr/testify/require"
)

func TestNewTLSKeyPairLoaderSnapshotCopyRaceFree(t *testing.T) {
	dir := t.TempDir()
	origHome := C.Path.HomeDir()
	C.SetHomeDir(dir)
	t.Cleanup(func() {
		C.SetHomeDir(origHome)
	})

	_, _, certPEM1, keyPEM1 := generateTestCAPEM(t, "reload1.example")
	_, _, certPEM2, keyPEM2 := generateTestCAPEM(t, "reload2.example")

	certPath := filepath.Join(dir, "cert.pem")
	keyPath := filepath.Join(dir, "key.pem")
	require.NoError(t, os.WriteFile(certPath, []byte(certPEM1), 0o600))
	require.NoError(t, os.WriteFile(keyPath, []byte(keyPEM1), 0o600))

	loader, err := NewTLSKeyPairLoader(certPath, keyPath)
	require.NoError(t, err)

	// Two calls must return distinct *tls.Certificate snapshots so callers cannot race on shared memory.
	c1, err := loader()
	require.NoError(t, err)
	c2, err := loader()
	require.NoError(t, err)
	require.NotSame(t, c1, c2)

	// Concurrent loads while files are updated on disk must be race-free.
	stop := make(chan struct{})
	var wg sync.WaitGroup
	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for {
				select {
				case <-stop:
					return
				default:
					cert, err := loader()
					if err == nil && cert != nil {
						_ = len(cert.Certificate)
						_ = cert.PrivateKey
					}
				}
			}
		}()
	}

	require.NoError(t, os.WriteFile(certPath, []byte(certPEM2), 0o600))
	require.NoError(t, os.WriteFile(keyPath, []byte(keyPEM2), 0o600))
	time.Sleep(100 * time.Millisecond)
	close(stop)
	wg.Wait()
}

func TestLoadCertificatesRejectsInvalidPEMFile(t *testing.T) {
	dir := t.TempDir()
	origHome := C.Path.HomeDir()
	C.SetHomeDir(dir)
	t.Cleanup(func() {
		C.SetHomeDir(origHome)
	})

	badFile := filepath.Join(dir, "bad.pem")
	require.NoError(t, os.WriteFile(badFile, []byte("not valid pem data"), 0o600))

	pool, err := LoadCertificates(badFile)
	require.Error(t, err)
	require.Nil(t, pool)

	_, _, validPEM, _ := generateTestCAPEM(t, "valid-file.example")
	goodFile := filepath.Join(dir, "good.pem")
	require.NoError(t, os.WriteFile(goodFile, []byte(validPEM), 0o600))

	pool, err = LoadCertificates(goodFile)
	require.NoError(t, err)
	require.NotNil(t, pool)
}
