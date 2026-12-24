package xhttp

import (
	"context"
	"errors"
	"io"
	"net"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/metacubex/http"
)

func TestPacketUpCloseFlushesBufferedTail(t *testing.T) {
	for _, fail := range []bool{false, true} {
		name := "success"
		if fail {
			name = "failed tail POST"
		}
		t.Run(name, func(t *testing.T) {
			wantErr := errors.New("in-memory upload failure")
			posts := make(chan string, 2)
			client, err := NewClient(&Config{
				Mode: "packet-up", Host: "local.test", ScMinPostsIntervalMs: "60000",
			}, func() http.RoundTripper {
				return funcRoundTripper(func(req *http.Request) (*http.Response, error) {
					if req.Method == http.MethodPost {
						defer req.Body.Close()
						body, err := io.ReadAll(req.Body)
						if err != nil {
							return nil, err
						}
						posts <- string(body)
						if fail {
							return nil, wantErr
						}
					}
					return packetUpTestOK(), nil
				})
			}, nil, false)
			if err != nil {
				t.Fatal(err)
			}
			defer client.Close()
			ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
			defer cancel()
			conn, err := client.Dial(ctx)
			if err != nil {
				t.Fatal(err)
			}
			defer conn.Close()
			const tail = "tail written before Close"
			if n, err := io.WriteString(conn, tail); n != len(tail) || err != nil {
				t.Fatalf("Write = (%d, %v), want (%d, nil)", n, err, len(tail))
			}
			select {
			case <-posts:
				t.Fatal("tail POST sent before Close despite long batch interval")
			default:
			}
			err = conn.Close()
			if fail && !errors.Is(err, wantErr) || !fail && err != nil {
				t.Fatalf("Close = %v, upload failure enabled: %t", err, fail)
			}
			select {
			case body := <-posts:
				if body != tail {
					t.Fatalf("tail POST = %q, want %q", body, tail)
				}
			default:
				t.Fatal("Close did not send buffered tail")
			}
		})
	}
}

func packetUpTestOK() *http.Response {
	return &http.Response{StatusCode: http.StatusOK, Body: io.NopCloser(strings.NewReader(""))}
}

func TestPacketUpCloseDrainsInflightAndTailInOrder(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	type post struct{ seq, body string }
	posts := make(chan post, 4)
	unblock := make(chan struct{})
	releaseFirst := sync.OnceFunc(func() { close(unblock) })
	defer releaseFirst()
	w := &PacketUpWriter{
		ctx: ctx, cancel: cancel, cfg: &Config{Host: "local.test"},
		scMaxEachPostBytes: 32, scMinPostsIntervalMs: Range{Min: 60000, Max: 60000},
		sessionID: "local-session",
		transport: funcRoundTripper(func(req *http.Request) (*http.Response, error) {
			defer req.Body.Close()
			body, err := io.ReadAll(req.Body)
			if err != nil {
				return nil, err
			}
			seq := req.URL.Path[strings.LastIndexByte(req.URL.Path, '/')+1:]
			posts <- post{seq, string(body)}
			if string(body) == "first" {
				select {
				case <-unblock:
				case <-req.Context().Done():
					return nil, req.Context().Err()
				}
			}
			return packetUpTestOK(), nil
		}),
	}
	w.writeCond = sync.Cond{L: &w.writeMu}
	if _, err := w.Write([]byte("first")); err != nil {
		t.Fatal(err)
	}
	go w.flush()
	select {
	case p := <-posts:
		if p != (post{"0", "first"}) {
			t.Fatalf("first POST = %#v", p)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("first POST did not reach transport")
	}
	if _, err := w.Write([]byte("tail")); err != nil {
		t.Fatal(err)
	}
	closed := make(chan error, 1)
	go func() { closed <- w.Close() }()
	deadline := time.NewTimer(2 * time.Second)
	defer deadline.Stop()
	tick := time.NewTicker(time.Millisecond)
	defer tick.Stop()
	for {
		w.writeMu.Lock()
		closing := w.closed
		w.writeMu.Unlock()
		if closing {
			break
		}
		select {
		case <-tick.C:
		case <-deadline.C:
			t.Fatal("Close did not stop accepting writes")
		}
	}
	if n, err := w.Write([]byte("late")); n != 0 || !errors.Is(err, net.ErrClosed) {
		t.Fatalf("Write during close = (%d, %v), want (0, net.ErrClosed)", n, err)
	}
	select {
	case err := <-closed:
		t.Fatalf("Close returned before in-flight POST finished: %v", err)
	default:
	}
	releaseFirst()
	select {
	case err := <-closed:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Close did not finish after in-flight POST")
	}
	select {
	case p := <-posts:
		if p != (post{"1", "tail"}) {
			t.Fatalf("final POST = %#v", p)
		}
	default:
		t.Fatal("tail POST was not sent")
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	select {
	case p := <-posts:
		t.Fatalf("unexpected additional POST: %#v", p)
	default:
	}
}
