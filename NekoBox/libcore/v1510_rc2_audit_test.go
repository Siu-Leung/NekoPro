package libcore

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"sync/atomic"
	"testing"
	"time"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing/service"
)

// startMockSocks5DNSServer runs a local SOCKS5 server that refuses CONNECT to
// blockedTarget (e.g. "1.1.1.1:53") and serves DNS-over-TCP answers on allowedTarget (e.g. "8.8.8.8:53").
func startMockSocks5DNSServer(t *testing.T, blockedTarget string, answerIP string, refuseAllTargets bool) (string, *atomic.Int32, *atomic.Int32) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen mock socks5: %v", err)
	}
	t.Cleanup(func() { _ = ln.Close() })

	var blockedHits atomic.Int32
	var allowedHits atomic.Int32

	go func() {
		for {
			c, acceptErr := ln.Accept()
			if acceptErr != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_ = conn.SetDeadline(time.Now().Add(3 * time.Second))
				hdr := make([]byte, 2)
				if _, err := io.ReadFull(conn, hdr); err != nil || hdr[0] != 5 {
					return
				}
				methods := make([]byte, int(hdr[1]))
				if _, err := io.ReadFull(conn, methods); err != nil {
					return
				}
				_, _ = conn.Write([]byte{5, 0})

				req := make([]byte, 4)
				if _, err := io.ReadFull(conn, req); err != nil || req[0] != 5 || req[1] != 1 {
					return
				}
				var host string
				switch req[3] {
				case 1:
					ip4 := make([]byte, 4)
					if _, err := io.ReadFull(conn, ip4); err != nil {
						return
					}
					host = net.IP(ip4).String()
				case 3:
					dlen := make([]byte, 1)
					if _, err := io.ReadFull(conn, dlen); err != nil {
						return
					}
					dom := make([]byte, int(dlen[0]))
					if _, err := io.ReadFull(conn, dom); err != nil {
						return
					}
					host = string(dom)
				case 4:
					ip6 := make([]byte, 16)
					if _, err := io.ReadFull(conn, ip6); err != nil {
						return
					}
					host = net.IP(ip6).String()
				default:
					return
				}
				portBuf := make([]byte, 2)
				if _, err := io.ReadFull(conn, portBuf); err != nil {
					return
				}
				target := net.JoinHostPort(host, itoaPort(binary.BigEndian.Uint16(portBuf)))

				if refuseAllTargets || target == blockedTarget {
					blockedHits.Add(1)
					// General SOCKS server failure (0x05)
					_, _ = conn.Write([]byte{5, 5, 0, 1, 0, 0, 0, 0, 0, 0})
					return
				}

				allowedHits.Add(1)
				// CONNECT succeeded
				_, _ = conn.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 53})

				var qLen uint16
				if err := binary.Read(conn, binary.BigEndian, &qLen); err != nil {
					return
				}
				qRaw := make([]byte, qLen)
				if _, err := io.ReadFull(conn, qRaw); err != nil {
					return
				}
				var qMsg mDNS.Msg
				if err := qMsg.Unpack(qRaw); err != nil || len(qMsg.Question) == 0 {
					return
				}
				resp := new(mDNS.Msg)
				resp.SetReply(&qMsg)
				if qMsg.Question[0].Qtype == mDNS.TypeA && answerIP != "" {
					resp.Answer = append(resp.Answer, &mDNS.A{
						Hdr: mDNS.RR_Header{
							Name:   qMsg.Question[0].Name,
							Rrtype: mDNS.TypeA,
							Class:  mDNS.ClassINET,
							Ttl:    60,
						},
						A: net.ParseIP(answerIP).To4(),
					})
				}
				respBytes, err := resp.Pack()
				if err != nil {
					return
				}
				_ = binary.Write(conn, binary.BigEndian, uint16(len(respBytes)))
				_, _ = conn.Write(respBytes)
			}(c)
		}
	}()

	return ln.Addr().String(), &blockedHits, &allowedHits
}

func TestQueryDNSOverSocks5FallsBackToSecondaryDNSAndDistinguishesDeadListener(t *testing.T) {
	dialer := &net.Dialer{Timeout: 2 * time.Second}

	// 1. Live SOCKS5 listener whose exit blocks 1.1.1.1:53 must fall back to 8.8.8.8:53
	// instead of returning errFailConnectSocks5.
	socksAddr, blockedHits, allowedHits := startMockSocks5DNSServer(t, "1.1.1.1:53", "93.184.216.34", false)
	addrs, err := queryDNSOverSocks5(context.Background(), dialer, socksAddr, "objects.githubusercontent.com")
	if err != nil {
		t.Fatalf("queryDNSOverSocks5 fallback failed: %v", err)
	}
	if blockedHits.Load() == 0 || allowedHits.Load() == 0 {
		t.Fatalf("expected 1.1.1.1:53 blocked (%d) and 8.8.8.8:53 queried (%d)", blockedHits.Load(), allowedHits.Load())
	}
	if len(addrs) != 1 || addrs[0] != netip.MustParseAddr("93.184.216.34") {
		t.Fatalf("unexpected resolved addrs: %v", addrs)
	}

	// 2. Live SOCKS5 listener where ALL remote DNS targets fail must return errUnsafeRedirect
	// (NOT errFailConnectSocks5, which would trick TrySocks5 into bypassing the live proxy directly!).
	refuseAllAddr, _, _ := startMockSocks5DNSServer(t, "", "", true)
	_, err = queryDNSOverSocks5(context.Background(), dialer, refuseAllAddr, "objects.githubusercontent.com")
	if err == nil {
		t.Fatal("expected error when all proxy DNS servers refuse CONNECT")
	}
	if errors.Is(err, errFailConnectSocks5) {
		t.Fatalf("remote proxy DNS failure must NOT wrap errFailConnectSocks5: %v", err)
	}
	if !errors.Is(err, errUnsafeRedirect) {
		t.Fatalf("expected errUnsafeRedirect, got: %v", err)
	}

	// 3. Dead local SOCKS5 listener MUST return errFailConnectSocks5 immediately on first server.
	deadLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	deadAddr := deadLn.Addr().String()
	_ = deadLn.Close()

	_, err = queryDNSOverSocks5(context.Background(), dialer, deadAddr, "objects.githubusercontent.com")
	if !errors.Is(err, errFailConnectSocks5) {
		t.Fatalf("dead local SOCKS5 listener err = %v, want errFailConnectSocks5", err)
	}
}

type mockConnManager struct {
	adapter.ConnectionManager
	closedCount atomic.Int32
}

func (m *mockConnManager) CloseAll() {
	m.closedCount.Add(1)
}

func TestResetAllConnectionsFalseInvokesConnectionManager(t *testing.T) {
	const minimalCfg = `{"log":{"disabled":true},"outbounds":[{"type":"direct","tag":"direct"}]}`
	inst, err := NewTestSingBoxInstance(minimalCfg, nil)
	if err != nil {
		t.Fatalf("NewTestSingBoxInstance: %v", err)
	}
	defer inst.Close()

	// Verify service-registered ConnectionManager was captured from ctx (not lost on bare baseCtx).
	if inst.connManager == nil || service.FromContext[adapter.ConnectionManager](inst.ctx) == nil {
		t.Fatal("BoxInstance failed to retain service-registered ConnectionManager")
	}

	spy := &mockConnManager{ConnectionManager: inst.connManager}
	inst.connManager = spy

	if err := inst.Start(); err != nil {
		t.Fatalf("Start: %v", err)
	}
	mainInstanceAccess.Lock()
	prevMain := mainInstance
	mainInstance = inst
	mainInstanceAccess.Unlock()
	t.Cleanup(func() {
		mainInstanceAccess.Lock()
		mainInstance = prevMain
		mainInstanceAccess.Unlock()
	})

	ResetAllConnections(false)
	if spy.closedCount.Load() != 1 {
		t.Fatalf("ResetAllConnections(false) CloseAll count = %d, want 1", spy.closedCount.Load())
	}
}

func TestEnsureAssetsReadyWaitsForAsyncExtractionAndSpeedTestCancelStart(t *testing.T) {
	// 1. EnsureAssetsReady blocks until pending async extraction completes.
	gate := make(chan struct{})
	assetsExtractMu.Lock()
	prevCh := assetsReadyCh
	assetsReadyCh = gate
	assetsExtractMu.Unlock()
	t.Cleanup(func() {
		assetsExtractMu.Lock()
		assetsReadyCh = prevCh
		assetsExtractMu.Unlock()
	})

	var completed atomic.Bool
	doneWaiting := make(chan struct{})
	go func() {
		EnsureAssetsReady()
		if completed.Load() {
			close(doneWaiting)
		}
	}()
	time.Sleep(15 * time.Millisecond)
	completed.Store(true)
	close(gate)

	select {
	case <-doneWaiting:
	case <-time.After(time.Second):
		t.Fatal("EnsureAssetsReady did not unblock or unblocked before gate closed")
	}

	// 2. SpeedTestSession.Cancel() cancels s.box context immediately.
	baseCtx, boxCancel := context.WithCancel(context.Background())
	sessCtx, sessCancel := context.WithCancel(context.Background())
	sess := &SpeedTestSession{
		ctx:    sessCtx,
		cancel: sessCancel,
		box:    &BoxInstance{ctx: baseCtx, cancel: boxCancel},
	}
	sess.Cancel()
	if baseCtx.Err() == nil {
		t.Fatal("SpeedTestSession.Cancel() did not cancel underlying BoxInstance context")
	}
}
