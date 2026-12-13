package libcore

import (
	"bytes"
	"context"
	"errors"
	"os"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

type mockFDTable struct {
	mu          sync.Mutex
	nextFD      int
	freePool    []int
	active      map[int]bool
	resultCalls int
	cancelCalls int
	closeCalls  int
	violations  []string
}

func newMockFDTable() *mockFDTable {
	return &mockFDTable{
		nextFD: 100,
		active: make(map[int]bool),
	}
}

func (m *mockFDTable) alloc() int {
	m.mu.Lock()
	defer m.mu.Unlock()
	var fd int
	if n := len(m.freePool); n > 0 {
		fd = m.freePool[n-1]
		m.freePool = m.freePool[:n-1]
	} else {
		fd = m.nextFD
		m.nextFD++
	}
	m.active[fd] = true
	return fd
}

func (m *mockFDTable) release(fd int, source string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	switch source {
	case "result":
		m.resultCalls++
	case "cancel":
		m.cancelCalls++
	case "close":
		m.closeCalls++
	}
	if !m.active[fd] {
		m.violations = append(m.violations, "double-release or invalid release of fd via "+source)
		return
	}
	delete(m.active, fd)
	// Immediately recycle fd to catch stale double-close races under -race.
	m.freePool = append(m.freePool, fd)
}

func (m *mockFDTable) assertClean(t *testing.T) {
	t.Helper()
	m.mu.Lock()
	defer m.mu.Unlock()
	if len(m.violations) > 0 {
		t.Fatalf("fd ownership violations: %v", m.violations)
	}
	if len(m.active) > 0 {
		t.Fatalf("leaked active fds: %v", m.active)
	}
}

func TestExecuteAndroidRawDNSQuerySingleOwnershipAndBounds(t *testing.T) {
	payload := []byte{0x12, 0x34, 0x01, 0x00}
	wantResp := []byte{0x12, 0x34, 0x81, 0x80, 0x00, 0x01}

	t.Run("success releases fd solely via android_res_nresult", func(t *testing.T) {
		fds := newMockFDTable()
		var pollCount int
		got, err := executeAndroidRawDNSQuery(context.Background(), 42, payload, androidRawDNSOps{
			send: func(network uint64, msg []byte) (int, error) {
				return fds.alloc(), nil
			},
			poll: func(fd int, timeoutMs int) (int, error) {
				pollCount++
				if pollCount == 1 {
					return 0, unix.EINTR
				}
				return 1, nil
			},
			result: func(fd int, resp []byte) (int, int) {
				fds.release(fd, "result")
				copy(resp, wantResp)
				return 0, len(wantResp)
			},
			cancel: func(fd int) {
				fds.release(fd, "cancel")
			},
			close: func(fd int) error {
				fds.release(fd, "close")
				return nil
			},
		})
		if err != nil || !bytes.Equal(got, wantResp) {
			t.Fatalf("got=(%x, %v), want %x", got, err, wantResp)
		}
		fds.assertClean(t)
		if fds.resultCalls != 1 || fds.cancelCalls != 0 || fds.closeCalls != 0 {
			t.Fatalf("unexpected release counts: result=%d cancel=%d close=%d", fds.resultCalls, fds.cancelCalls, fds.closeCalls)
		}
	})

	t.Run("oversized n > len(response) and negative/zero result never panic or double-close", func(t *testing.T) {
		for _, nVal := range []int{65535, 65, 0, -int(unix.EIO)} {
			fds := newMockFDTable()
			got, err := executeAndroidRawDNSQuery(context.Background(), 42, payload, androidRawDNSOps{
				bufSize: 64,
				send: func(uint64, []byte) (int, error) {
					return fds.alloc(), nil
				},
				poll: func(int, int) (int, error) {
					return 1, nil
				},
				result: func(fd int, resp []byte) (int, int) {
					fds.release(fd, "result")
					return 0, nVal
				},
				cancel: func(fd int) {
					fds.release(fd, "cancel")
				},
				close: func(fd int) error {
					fds.release(fd, "close")
					return nil
				},
			})
			if got != nil || err == nil {
				t.Fatalf("nVal=%d: expected error and nil slice, got (%v, %v)", nVal, got, err)
			}
			if nVal > 64 && !errors.Is(err, unix.EMSGSIZE) {
				t.Fatalf("nVal=%d: err = %v, want EMSGSIZE", nVal, err)
			}
			if nVal == 0 && !errors.Is(err, os.ErrInvalid) {
				t.Fatalf("nVal=0: err = %v, want os.ErrInvalid", err)
			}
			if nVal < 0 && !errors.Is(err, unix.EIO) {
				t.Fatalf("nVal=%d: err = %v, want EIO", nVal, err)
			}
			fds.assertClean(t)
		}
	})

	t.Run("timeout, context cancel, and poll error release fd once via cancel or close fallback", func(t *testing.T) {
		for _, withCancelSym := range []bool{true, false} {
			fds := newMockFDTable()
			makeOps := func(pollFn func(int, int) (int, error)) androidRawDNSOps {
				ops := androidRawDNSOps{
					timeout: 20 * time.Millisecond,
					send: func(uint64, []byte) (int, error) {
						return fds.alloc(), nil
					},
					poll: pollFn,
					result: func(fd int, resp []byte) (int, int) {
						fds.release(fd, "result")
						return 0, 1
					},
					close: func(fd int) error {
						fds.release(fd, "close")
						return nil
					},
				}
				if withCancelSym {
					ops.cancel = func(fd int) {
						fds.release(fd, "cancel")
					}
				}
				return ops
			}

			// 1. Timeout
			if _, err := executeAndroidRawDNSQuery(context.Background(), 1, payload, makeOps(func(fd int, ms int) (int, error) {
				time.Sleep(5 * time.Millisecond)
				return 0, nil
			})); !errors.Is(err, context.DeadlineExceeded) {
				t.Fatalf("withCancel=%v timeout err = %v, want DeadlineExceeded", withCancelSym, err)
			}

			// 2. Context cancellation
			ctx, cancel := context.WithCancel(context.Background())
			if _, err := executeAndroidRawDNSQuery(ctx, 1, payload, makeOps(func(fd int, ms int) (int, error) {
				cancel()
				return 0, nil
			})); !errors.Is(err, context.Canceled) {
				t.Fatalf("withCancel=%v cancel err = %v, want Canceled", withCancelSym, err)
			}

			// 3. Poll error
			if _, err := executeAndroidRawDNSQuery(context.Background(), 1, payload, makeOps(func(fd int, ms int) (int, error) {
				return 0, unix.EBADF
			})); !errors.Is(err, unix.EBADF) {
				t.Fatalf("withCancel=%v poll err = %v, want EBADF", withCancelSym, err)
			}

			fds.assertClean(t)
			if withCancelSym && (fds.cancelCalls != 3 || fds.closeCalls != 0) {
				t.Fatalf("expected 3 cancel calls and 0 close calls, got cancel=%d close=%d", fds.cancelCalls, fds.closeCalls)
			}
			if !withCancelSym && (fds.closeCalls != 3 || fds.cancelCalls != 0) {
				t.Fatalf("expected 3 close calls and 0 cancel calls, got close=%d cancel=%d", fds.closeCalls, fds.cancelCalls)
			}
		}
	})

	for _, cancelInResult := range []bool{false, true} {
		name := "cancel during poll"
		if cancelInResult {
			name = "cancel during result"
		}
		t.Run(name, func(t *testing.T) {
			fds := newMockFDTable()
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			got, err := executeAndroidRawDNSQuery(ctx, 42, payload, androidRawDNSOps{
				send: func(uint64, []byte) (int, error) {
					return fds.alloc(), nil
				},
				poll: func(int, int) (int, error) {
					if !cancelInResult {
						cancel()
					}
					return 1, nil
				},
				result: func(fd int, resp []byte) (int, int) {
					fds.release(fd, "result")
					cancel()
					copy(resp, wantResp)
					return 0, len(wantResp)
				},
				cancel: func(fd int) { fds.release(fd, "cancel") },
			})
			if got != nil || !errors.Is(err, context.Canceled) {
				t.Fatalf("got=(%x, %v), want nil and Canceled", got, err)
			}
			fds.assertClean(t)
			if cancelInResult && (fds.resultCalls != 1 || fds.cancelCalls != 0) {
				t.Fatalf("did not transfer ownership to result exactly once")
			}
			if !cancelInResult && (fds.resultCalls != 0 || fds.cancelCalls != 1) {
				t.Fatalf("did not cancel without transferring ownership")
			}
		})
	}

	t.Run("concurrent recycled fd storm under -race", func(t *testing.T) {
		fds := newMockFDTable()
		var seq atomic.Int64
		var wg sync.WaitGroup
		for worker := 0; worker < 32; worker++ {
			wg.Add(1)
			go func() {
				defer wg.Done()
				for iter := 0; iter < 15; iter++ {
					mode := seq.Add(1) % 5
					ctx, cancel := context.WithCancel(context.Background())
					_, _ = executeAndroidRawDNSQuery(ctx, 100, payload, androidRawDNSOps{
						bufSize: 32,
						timeout: 10 * time.Millisecond,
						send: func(uint64, []byte) (int, error) {
							return fds.alloc(), nil
						},
						poll: func(fd int, ms int) (int, error) {
							switch mode {
							case 0, 1:
								return 1, nil
							case 2:
								cancel()
								return 0, nil
							case 3:
								return 0, unix.ENETDOWN
							default:
								time.Sleep(4 * time.Millisecond)
								return 0, nil
							}
						},
						result: func(fd int, resp []byte) (int, int) {
							fds.release(fd, "result")
							if mode == 1 {
								return 0, 128 // oversized > 32
							}
							copy(resp, wantResp)
							return 0, len(wantResp)
						},
						cancel: func(fd int) {
							fds.release(fd, "cancel")
						},
						close: func(fd int) error {
							fds.release(fd, "close")
							return nil
						},
					})
					cancel()
				}
			}()
		}
		wg.Wait()
		fds.assertClean(t)
	})
}
