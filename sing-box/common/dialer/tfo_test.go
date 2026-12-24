package dialer

import (
	"context"
	"errors"
	"io"
	"net"
	"os"
	"syscall"
	"testing"
	"time"

	"github.com/database64128/tfo-go/v2"
	M "github.com/sagernet/sing/common/metadata"
)

const slowOpenTestTimeout = 3 * time.Second

func openTestSlowConn(t *testing.T, control func(context.Context, string, string, syscall.RawConn) error) (net.Conn, *net.TCPListener) {
	t.Helper()
	listener, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = listener.Close() })
	checkTFOTestError(t, listener.SetDeadline(time.Now().Add(slowOpenTestTimeout)))
	dialer := &tfo.Dialer{
		Dialer:   net.Dialer{Timeout: slowOpenTestTimeout, ControlContext: control},
		Fallback: true,
	}
	conn, err := DialSlowContext(dialer, context.Background(), "", "tcp4", M.ParseSocksaddr(listener.Addr().String()))
	checkTFOTestError(t, err)
	t.Cleanup(func() { _ = conn.Close() })
	return conn, listener
}

func checkTFOTestError(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func checkTFOPayload(t *testing.T, reader io.Reader, want string) {
	t.Helper()
	b := make([]byte, len(want))
	_, err := io.ReadFull(reader, b)
	if err != nil || string(b) != want {
		t.Fatalf("read = (%q, %v), want %q", b, err, want)
	}
}

func TestSlowOpenDeadlineOverride(t *testing.T) {
	for _, mode := range []string{"refresh expired read", "replace both", "clear both", "clear read", "clear write", "expired first write"} {
		t.Run(mode, func(t *testing.T) {
			conn, listener := openTestSlowConn(t, nil)
			future := time.Now().Add(slowOpenTestTimeout)
			past := time.Now().Add(-time.Second)
			var err error
			switch mode {
			case "clear read":
				checkTFOTestError(t, conn.SetDeadline(past))
				checkTFOTestError(t, conn.SetReadDeadline(time.Time{}))
				err = conn.SetWriteDeadline(future)
			case "clear write":
				checkTFOTestError(t, conn.SetDeadline(past))
				checkTFOTestError(t, conn.SetWriteDeadline(time.Time{}))
				err = conn.SetReadDeadline(future)
			case "replace both", "clear both":
				checkTFOTestError(t, conn.SetReadDeadline(past))
				checkTFOTestError(t, conn.SetWriteDeadline(past))
				if mode == "replace both" {
					err = conn.SetDeadline(future)
				} else {
					err = conn.SetDeadline(time.Time{})
				}
			case "expired first write":
				checkTFOTestError(t, conn.SetWriteDeadline(past))
				if n, err := conn.Write([]byte("must not be sent")); n != 0 || !errors.Is(err, os.ErrDeadlineExceeded) {
					t.Fatalf("expired first Write = (%d, %v)", n, err)
				}
				err = conn.SetDeadline(future)
			default:
				err = conn.SetReadDeadline(past)
			}
			checkTFOTestError(t, err)
			n, err := conn.Write([]byte("Q"))
			if n != 1 || err != nil {
				t.Fatalf("Write = (%d, %v)", n, err)
			}
			peer, err := listener.AcceptTCP()
			checkTFOTestError(t, err)
			defer peer.Close()
			checkTFOTestError(t, peer.SetDeadline(future))
			checkTFOPayload(t, peer, "Q")
			_, err = peer.Write([]byte("R"))
			checkTFOTestError(t, err)
			if mode == "refresh expired read" {
				if n, err := conn.Read(make([]byte, 1)); n != 0 || !errors.Is(err, os.ErrDeadlineExceeded) {
					t.Fatalf("expired Read = (%d, %v)", n, err)
				}
				checkTFOTestError(t, conn.SetDeadline(future))
			}
			checkTFOPayload(t, conn, "R")
		})
	}
}

func TestSlowOpenWaitingReadDeadline(t *testing.T) {
	for _, writeTo := range []bool{false, true} {
		name := "Read"
		if writeTo {
			name = "WriteTo"
		}
		t.Run(name, func(t *testing.T) {
			conn, _ := openTestSlowConn(t, nil)
			result := make(chan error, 1)
			go func() {
				if writeTo {
					_, err := conn.(io.WriterTo).WriteTo(io.Discard)
					result <- err
				} else {
					_, err := conn.Read(make([]byte, 1))
					result <- err
				}
			}()
			checkTFOTestError(t, conn.SetReadDeadline(time.Now().Add(25*time.Millisecond)))
			select {
			case err := <-result:
				if !errors.Is(err, os.ErrDeadlineExceeded) {
					t.Fatalf("%s: %v", name, err)
				}
			case <-time.After(slowOpenTestTimeout):
				t.Fatal("deadline did not wake read waiting for the first write")
			}
		})
	}
}

func TestSlowOpenInFlightWriteDeadline(t *testing.T) {
	for _, mode := range []string{"set during dial", "expires during dial", "clear during dial", "extend during dial"} {
		t.Run(mode, func(t *testing.T) {
			entered := make(chan struct{}, 1)
			release := make(chan struct{})
			conn, listener := openTestSlowConn(t, func(ctx context.Context, _, _ string, _ syscall.RawConn) error {
				entered <- struct{}{}
				select {
				case <-release:
					return nil
				case <-ctx.Done():
					return ctx.Err()
				}
			})
			originalDeadline := time.Now().Add(150 * time.Millisecond)
			if mode == "expires during dial" {
				checkTFOTestError(t, conn.SetWriteDeadline(originalDeadline))
			}
			result := make(chan error, 1)
			go func() {
				_, err := conn.Write([]byte("Q"))
				result <- err
			}()
			select {
			case <-entered:
			case <-time.After(slowOpenTestTimeout):
				t.Fatal("never entered dial control callback")
			}
			wantTimeout := mode == "set during dial" || mode == "expires during dial"
			switch mode {
			case "set during dial":
				checkTFOTestError(t, conn.SetWriteDeadline(time.Now().Add(25*time.Millisecond)))
			case "clear during dial":
				originalDeadline = time.Now().Add(50 * time.Millisecond)
				checkTFOTestError(t, conn.SetWriteDeadline(originalDeadline))
				checkTFOTestError(t, conn.SetWriteDeadline(time.Time{}))
			case "extend during dial":
				originalDeadline = time.Now().Add(50 * time.Millisecond)
				checkTFOTestError(t, conn.SetWriteDeadline(originalDeadline))
				checkTFOTestError(t, conn.SetDeadline(time.Now().Add(slowOpenTestTimeout)))
			}
			if !wantTimeout {
				// Keep the dial pending past the original deadline.
				time.Sleep(time.Until(originalDeadline.Add(20 * time.Millisecond)))
				close(release)
			}
			select {
			case err := <-result:
				if wantTimeout && !errors.Is(err, os.ErrDeadlineExceeded) || !wantTimeout && err != nil {
					t.Fatalf("first Write = %v (want timeout: %v)", err, wantTimeout)
				}
			case <-time.After(slowOpenTestTimeout):
				t.Fatal("first Write did not return")
			}
			if wantTimeout {
				// A failed attempt blocked in Control must not poison the next write.
				close(release)
				checkTFOTestError(t, conn.SetWriteDeadline(time.Now().Add(slowOpenTestTimeout)))
				_, err := conn.Write([]byte("Q"))
				checkTFOTestError(t, err)
			}
			peer, err := listener.AcceptTCP()
			checkTFOTestError(t, err)
			defer peer.Close()
			checkTFOTestError(t, peer.SetDeadline(time.Now().Add(slowOpenTestTimeout)))
			checkTFOPayload(t, peer, "Q")
		})
	}
}
