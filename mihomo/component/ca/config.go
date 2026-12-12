package ca

import (
	"crypto/x509"
	_ "embed"
	"errors"
	"fmt"
	"os"
	"strconv"
	"strings"
	"sync"

	"github.com/metacubex/mihomo/common/once"
	"github.com/metacubex/mihomo/ntp"

	"github.com/metacubex/tls"
)

var globalCertPool *x509.CertPool
var mutex sync.RWMutex
var errNotMatch = errors.New("certificate fingerprints do not match")

//go:embed ca-certificates.crt
var _CaCertificates []byte
var DisableEmbedCa, _ = strconv.ParseBool(os.Getenv("DISABLE_EMBED_CA"))
var DisableSystemCa, _ = strconv.ParseBool(os.Getenv("DISABLE_SYSTEM_CA"))

func newBaseCertPool() *x509.CertPool {
	var pool *x509.CertPool
	var err error
	if DisableSystemCa {
		pool = x509.NewCertPool()
	} else {
		pool, err = x509.SystemCertPool()
		if err != nil || pool == nil {
			pool = x509.NewCertPool()
		}
	}
	if !DisableEmbedCa {
		pool.AppendCertsFromPEM(_CaCertificates)
	}
	return pool
}

func AddCertificate(certificate string) error {
	mutex.Lock()
	defer mutex.Unlock()

	if certificate == "" {
		return fmt.Errorf("certificate is empty")
	}

	var nextPool *x509.CertPool
	if globalCertPool == nil {
		nextPool = newBaseCertPool()
	} else {
		nextPool = globalCertPool.Clone()
	}

	if nextPool.AppendCertsFromPEM([]byte(certificate)) {
		globalCertPool = nextPool
		return nil
	} else if cert, err := x509.ParseCertificate([]byte(certificate)); err == nil {
		nextPool.AddCert(cert)
		globalCertPool = nextPool
		return nil
	} else {
		return fmt.Errorf("add certificate failed")
	}
}

// ReplaceCustomCertificates atomically rebuilds globalCertPool from the base
// system/embedded roots plus optional PEM certificates in a single critical
// section without mutating previously returned *x509.CertPool instances.
func ReplaceCustomCertificates(pemBytes []byte) error {
	mutex.Lock()
	defer mutex.Unlock()

	nextPool := newBaseCertPool()
	if len(strings.TrimSpace(string(pemBytes))) > 0 {
		if !nextPool.AppendCertsFromPEM(pemBytes) {
			return fmt.Errorf("add certificate failed")
		}
	}
	globalCertPool = nextPool
	return nil
}

func initializeCertPool() {
	globalCertPool = newBaseCertPool()
}

func ResetCertificate() {
	mutex.Lock()
	defer mutex.Unlock()
	initializeCertPool()
}

func GetCertPool() *x509.CertPool {
	mutex.Lock()
	defer mutex.Unlock()
	if globalCertPool == nil {
		initializeCertPool()
	}
	return globalCertPool
}

func cloneGlobalCertPool() *x509.CertPool {
	mutex.Lock()
	defer mutex.Unlock()
	if globalCertPool == nil {
		initializeCertPool()
	}
	if globalCertPool == nil {
		return x509.NewCertPool()
	}
	return globalCertPool.Clone()
}

type Option struct {
	TLSConfig      *tls.Config
	Fingerprint    string
	NameCertVerify string
	ZeroTrust      bool
	CustomCA       string
	CustomCAOnly   bool
	Certificate    string
	PrivateKey     string
}

func GetTLSConfig(opt Option) (tlsConfig *tls.Config, err error) {
	tlsConfig = opt.TLSConfig
	if tlsConfig == nil {
		tlsConfig = &tls.Config{}
	}
	tlsConfig.Time = ntp.Now

	if customCA := strings.TrimSpace(opt.CustomCA); customCA != "" {
		var pool *x509.CertPool
		if opt.CustomCAOnly {
			pool = x509.NewCertPool()
		} else if opt.ZeroTrust {
			if base := zeroTrustCertPool(); base != nil {
				pool = base.Clone()
			} else {
				pool = x509.NewCertPool()
			}
		} else {
			pool = cloneGlobalCertPool()
		}
		if !pool.AppendCertsFromPEM([]byte(customCA)) {
			return nil, errors.New("failed to parse custom CA certificate PEM")
		}
		tlsConfig.RootCAs = pool
	} else if opt.ZeroTrust {
		tlsConfig.RootCAs = zeroTrustCertPool()
	} else {
		tlsConfig.RootCAs = GetCertPool()
	}

	if len(opt.Fingerprint) > 0 {
		verifier, err := NewFingerprintVerifier(opt.Fingerprint, tlsConfig.Time)
		if err != nil {
			return nil, err
		}
		tlsConfig.VerifyConnection = func(state tls.ConnectionState) error {
			// [ConnectionState.ServerName] can return the actual ServerName needed for verification,
			// avoiding inconsistencies caused by [tlsConfig.ServerName] being modified after the [NewFingerprintVerifier] call.
			// https://github.com/golang/go/issues/36736#issuecomment-587925536
			serverName := state.ServerName
			if opt.NameCertVerify != "" {
				serverName = opt.NameCertVerify
			}
			return verifier(state.PeerCertificates, serverName)
		}
		tlsConfig.InsecureSkipVerify = true
	} else if opt.NameCertVerify != "" {
		verifier := NewNameCertVerifier(opt.NameCertVerify, tlsConfig.RootCAs, tlsConfig.Time)
		tlsConfig.VerifyConnection = func(state tls.ConnectionState) error {
			return verifier(state.PeerCertificates)
		}
		tlsConfig.InsecureSkipVerify = true
	}

	if len(opt.Certificate) > 0 || len(opt.PrivateKey) > 0 {
		certLoader, err := NewTLSKeyPairLoader(opt.Certificate, opt.PrivateKey)
		if err != nil {
			return nil, err
		}
		tlsConfig.GetClientCertificate = func(*tls.CertificateRequestInfo) (*tls.Certificate, error) {
			return certLoader()
		}
	}
	return tlsConfig, nil
}

var zeroTrustCertPool = once.OnceValue(func() *x509.CertPool {
	if len(_CaCertificates) != 0 { // always using embed cert first
		zeroTrustCertPool := x509.NewCertPool()
		if zeroTrustCertPool.AppendCertsFromPEM(_CaCertificates) {
			return zeroTrustCertPool
		}
	}
	return nil // fallback to system pool
})
