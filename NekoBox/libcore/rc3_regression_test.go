package libcore

import (
	"context"
	"errors"
	"net"
	"sync/atomic"
	"testing"
	"time"
)

func TestRC3SOCKS5BlackholeNeverTriggersDirectFallback(t *testing.T) {
	// Local SOCKS5 listener responds normally to greeting (proves local listener is alive),
	// but blackholes CONNECT to 1.1.1.1:53 so the inner 5s budget is exhausted.
	socksLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer socksLn.Close()
	go func() {
		for {
			c, err := socksLn.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer c.Close()
				buf := make([]byte, 1024)
				n, err := c.Read(buf)
				if err != nil || n < 3 {
					return
				}
				_, _ = c.Write([]byte{0x05, 0x00})
				n, err = c.Read(buf)
				if err != nil || n < 10 {
					return
				}
				// Never answer CONNECT -> blackhole until client closes.
				_, _ = c.Read(make([]byte, 8))
			}(c)
		}
	}()

	var osDNSCalls atomic.Int32
	prevLookup := lookupIPAddrFunc
	lookupIPAddrFunc = func(ctx context.Context, host string) ([]net.IPAddr, error) {
		osDNSCalls.Add(1)
		return []net.IPAddr{{IP: net.ParseIP("93.184.216.34")}}, nil
	}
	defer func() { lookupIPAddrFunc = prevLookup }()

	// 1. Direct queryDNSOverSocks5 with 1.2s parent budget: 8.8.8.8 sub-budget must be attempted.
	dialer := &net.Dialer{Timeout: time.Second}
	ctx1, cancel1 := context.WithTimeout(context.Background(), 1200*time.Millisecond)
	defer cancel1()
	_, err = queryDNSOverSocks5(ctx1, dialer, socksLn.Addr().String(), "blackhole-check.example.com")
	if err == nil || errors.Is(err, errFailConnectSocks5) {
		t.Fatalf("blackhole queryDNSOverSocks5 err = %v, want non-errFailConnectSocks5 failure", err)
	}

	// 2. TrySocks5 on cross-origin redirect when local listener IS alive but remote blackholes:
	//    must NOT leak to OS DNS (lookupIPAddrFunc must stay at 0 calls).
	client := NewHttpClient().(*httpClient)
	client.TrySocks5(int32(socksLn.Addr().(*net.TCPAddr).Port))
	defer client.Close()

	guardedCtx := withCrossOriginRedirectGuard(context.Background())
	guardedCtx, cancelG := context.WithTimeout(guardedCtx, 3*time.Second)
	defer cancelG()
	conn, dialErr := client.h1h2Transport.DialContext(guardedCtx, "tcp", "cdn-redirect.example.com:443")
	if conn != nil {
		_ = conn.Close()
		t.Fatal("expected cross-origin blackhole redirect dial to fail closed")
	}
	if dialErr == nil {
		t.Fatal("expected non-nil error")
	}
	if got := osDNSCalls.Load(); got != 0 {
		t.Fatalf("cross-origin redirect leaked to OS DNS (%d lookups)", got)
	}
}

func TestRC3SpeedTestCloseDoesNotDeadlockWhenBoxStartBlocks(t *testing.T) {
	// Simulate started=true while box.Start() is stuck (s.done never closed by run):
	// Close() must return within the bounded timeout instead of deadlocking forever.
	s := &SpeedTestSession{
		ctx:     context.Background(),
		cancel:  func() {},
		done:    make(chan struct{}),
		started: true,
		box:     &BoxInstance{},
	}
	returned := make(chan struct{})
	go func() {
		_ = s.Close()
		close(returned)
	}()
	select {
	case <-returned:
		// Returned cleanly via bounded timeout path.
	case <-time.After(8 * time.Second):
		t.Fatal("SpeedTestSession.Close() deadlocked past bounded timeout")
	}
}
