package encryption

import (
	"crypto/ecdh"
	"crypto/rand"
	"fmt"
	"io"
	"net"
	"runtime"
	"strings"
	"testing"
	"time"
)

func TestHasAESGCMHardwareSupport(t *testing.T) {
	fmt.Println("HasAESGCMHardwareSupport:", HasAESGCMHardwareSupport)

	if runtime.GOARCH == "arm64" && runtime.GOOS == "darwin" {
		// It should be supported starting from Apple Silicon M1
		// https://github.com/golang/go/blob/go1.25.0/src/internal/cpu/cpu_arm64_darwin.go#L26-L30
		if !HasAESGCMHardwareSupport {
			t.Errorf("For ARM64 Darwin platforms (excluding iOS), AES GCM hardware acceleration should always be available.")
		}
	}
}

func tcpPair(t *testing.T) (net.Conn, net.Conn) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()

	accepted := make(chan net.Conn, 1)
	go func() {
		c, err := ln.Accept()
		if err == nil {
			accepted <- c
		}
	}()

	clientConn, err := net.Dial("tcp", ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	serverConn := <-accepted
	return clientConn, serverConn
}

func TestClientHandshakeRejectsTamperedEncryptedPfsPublicKey(t *testing.T) {
	priv, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}

	server := &ServerInstance{}
	if err := server.Init([][]byte{priv.Bytes()}, 0, 0, 0, "100-100-100"); err != nil {
		t.Fatalf("server.Init: %v", err)
	}
	defer server.Close()

	client := &ClientInstance{}
	if err := client.Init([][]byte{priv.PublicKey().Bytes()}, 0, 0, "100-100-100"); err != nil {
		t.Fatalf("client.Init: %v", err)
	}

	// 1. Sanity check: valid handshake succeeds.
	cConn, sConn := tcpPair(t)
	serverErrCh := make(chan error, 1)
	go func() {
		_, err := server.Handshake(sConn, nil)
		serverErrCh <- err
	}()
	if _, err := client.Handshake(cConn); err != nil {
		t.Fatalf("valid client.Handshake failed: %v", err)
	}
	if err := <-serverErrCh; err != nil {
		t.Fatalf("valid server.Handshake failed: %v", err)
	}
	_ = cConn.Close()
	_ = sConn.Close()

	// 2. MITM tamper: send random/corrupted 1136-byte encryptedPfsPublicKey and nothing else.
	// With the AEAD Open error check in place, client.Handshake must fail immediately
	// with a message authentication error instead of blocking to read the ticket.
	cConn2, sConn2 := tcpPair(t)
	defer cConn2.Close()
	defer sConn2.Close()

	go func() {
		tampered := make([]byte, 1088+32+16)
		_, _ = rand.Read(tampered)
		_, _ = sConn2.Write(tampered)
		// Drain client's write so TCP buffer never stalls.
		_, _ = io.Copy(io.Discard, sConn2)
	}()

	_ = cConn2.SetDeadline(time.Now().Add(2 * time.Second))
	_, err = client.Handshake(cConn2)
	if err == nil {
		t.Fatal("expected client.Handshake to fail on tampered encryptedPfsPublicKey")
	}
	if !strings.Contains(err.Error(), "authentication failed") && !strings.Contains(err.Error(), "message authentication") {
		t.Fatalf("expected AEAD authentication error, got %v", err)
	}
}
