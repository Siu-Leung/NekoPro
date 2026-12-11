package tls

import (
	"crypto/ed25519"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha512"
	"crypto/x509"
	"io"
	"net"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	utls "github.com/metacubex/utls"
)

func TestRealityVerifierEmptyPeerCertificatesNoPanic(t *testing.T) {
	verifier := &realityVerifier{
		serverName: "example.com",
		authKey:    make([]byte, 32),
	}

	err := verifier.VerifyConnection(utls.ConnectionState{
		PeerCertificates: nil,
	})
	if err == nil {
		t.Fatal("expected error when peer presents no certificates")
	}
	if !strings.Contains(err.Error(), "no certificates") {
		t.Fatalf("unexpected error: %v", err)
	}
	if verifier.verified {
		t.Fatal("expected verifier.verified to remain false")
	}
}

func TestRealityVerifierValidEd25519HMAC(t *testing.T) {
	pub, _, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	authKey := []byte("0123456789abcdef0123456789abcdef")
	h := hmac.New(sha512.New, authKey)
	h.Write(pub)
	sig := h.Sum(nil)

	verifier := &realityVerifier{
		serverName: "example.com",
		authKey:    authKey,
	}
	cert := &x509.Certificate{
		PublicKey: pub,
		Signature: sig,
	}
	if err := verifier.VerifyConnection(utls.ConnectionState{
		PeerCertificates: []*x509.Certificate{cert},
	}); err != nil {
		t.Fatalf("VerifyConnection failed for valid REALITY signature: %v", err)
	}
	if !verifier.verified {
		t.Fatal("expected verifier.verified to be true")
	}
}

func TestRealityVerifierInvalidSignatureRejectsUntrustedCert(t *testing.T) {
	pub, _, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	verifier := &realityVerifier{
		serverName: "example.com",
		authKey:    []byte("0123456789abcdef0123456789abcdef"),
	}
	cert := &x509.Certificate{
		PublicKey: pub,
		Signature: make([]byte, 64),
	}
	if err := verifier.VerifyConnection(utls.ConnectionState{
		PeerCertificates: []*x509.Certificate{cert},
	}); err == nil {
		t.Fatal("expected invalid REALITY signature with untrusted cert to fail")
	}
	if verifier.verified {
		t.Fatal("expected verifier.verified to remain false")
	}
}

type trackingCloseConn struct {
	net.Conn
	closed atomic.Bool
}

func (c *trackingCloseConn) Close() error {
	c.closed.Store(true)
	return c.Conn.Close()
}

func TestRealityClientFallbackBoundedOnTarpitServer(t *testing.T) {
	if realityFallbackTimeout != 10*time.Second {
		t.Fatalf("realityFallbackTimeout = %v, want 10s", realityFallbackTimeout)
	}

	t.Run("silent TCP tarpit exits within timeout and closes socket", func(t *testing.T) {
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatalf("listen: %v", err)
		}
		defer ln.Close()

		serverDone := make(chan struct{})
		go func() {
			defer close(serverDone)
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			defer conn.Close()
			// Drain client bytes forever without ever sending a response (tarpit).
			_, _ = io.Copy(io.Discard, conn)
		}()

		rawConn, err := net.Dial("tcp", ln.Addr().String())
		if err != nil {
			t.Fatalf("dial: %v", err)
		}
		tracked := &trackingCloseConn{Conn: rawConn}

		done := make(chan struct{})
		start := time.Now()
		go func() {
			defer close(done)
			realityClientFallbackWithTimeout(tracked, "example.com", utls.HelloChrome_Auto, 150*time.Millisecond)
		}()

		select {
		case <-done:
		case <-time.After(2 * time.Second):
			_ = rawConn.Close()
			t.Fatal("realityClientFallback leaked goroutine on silent TCP tarpit")
		}
		if elapsed := time.Since(start); elapsed > 1500*time.Millisecond {
			t.Fatalf("realityClientFallback took too long on tarpit: %v", elapsed)
		}
		if !tracked.closed.Load() {
			t.Fatal("expected realityClientFallback to close uConn on timeout")
		}
		select {
		case <-serverDone:
		case <-time.After(2 * time.Second):
			t.Fatal("expected server connection to observe EOF after uConn closed")
		}
	})

	t.Run("blocked write tarpit exits within timeout and closes socket", func(t *testing.T) {
		clientSide, serverSide := net.Pipe()
		defer serverSide.Close()
		tracked := &trackingCloseConn{Conn: clientSide}

		done := make(chan struct{})
		go func() {
			defer close(done)
			realityClientFallbackWithTimeout(tracked, "example.com", utls.HelloChrome_Auto, 150*time.Millisecond)
		}()

		select {
		case <-done:
		case <-time.After(2 * time.Second):
			_ = serverSide.Close()
			t.Fatal("realityClientFallback leaked goroutine on blocked-write tarpit")
		}
		if !tracked.closed.Load() {
			t.Fatal("expected realityClientFallback to close uConn on blocked-write timeout")
		}
	})
}
