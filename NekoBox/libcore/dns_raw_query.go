package libcore

import (
	"context"
	"errors"
	"os"
	"time"

	"golang.org/x/sys/unix"
)

const defaultAndroidRawDNSBufferSize = 8192

type androidRawDNSOps struct {
	send    func(network uint64, msg []byte) (int, error)
	poll    func(fd int, timeoutMs int) (int, error)
	result  func(fd int, resp []byte) (rcode int, n int)
	cancel  func(fd int)       // Optional: android_res_cancel(fd), which closes fd per NDK contract.
	close   func(fd int) error // Fallback: unix.Close(fd) when android_res_cancel is unavailable.
	bufSize int
	timeout time.Duration
}

// executeAndroidRawDNSQuery runs the Android NDK multinetwork raw DNS query state
// machine with strict single-ownership fd lifecycle and response bounds checking:
//   - On cancellation, timeout, or poll error before android_res_nresult: releases
//     fd once via ops.cancel(fd) if available, otherwise ops.close(fd).
//   - Once ops.result(fd, response) (android_res_nresult) is invoked: NDK always
//     closes fd before returning, so ownership is transferred beforehand and fd is
//     never closed a second time regardless of the returned byte count or errno.
func executeAndroidRawDNSQuery(ctx context.Context, networkHandle int64, request []byte, ops androidRawDNSOps) ([]byte, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if len(request) == 0 {
		return nil, errors.New("empty payload")
	}
	fd, err := ops.send(uint64(networkHandle), request)
	if err != nil {
		return nil, err
	}
	if fd < 0 {
		return nil, unix.Errno(-fd)
	}

	fdOwned := true
	defer func() {
		if !fdOwned {
			return
		}
		fdOwned = false
		if ops.cancel != nil {
			ops.cancel(fd)
			return
		}
		if ops.close != nil {
			_ = ops.close(fd)
		}
	}()

	maxWait := ops.timeout
	if maxWait <= 0 {
		maxWait = 5 * time.Second
	}
	deadline := time.Now().Add(maxWait)
	if ctxDeadline, ok := ctx.Deadline(); ok && ctxDeadline.Before(deadline) {
		deadline = ctxDeadline
	}

	for {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		remaining := time.Until(deadline)
		if remaining <= 0 {
			return nil, context.DeadlineExceeded
		}
		sliceMs := int(remaining.Milliseconds())
		if sliceMs > 200 {
			sliceMs = 200
		}
		if sliceMs < 1 {
			sliceMs = 1
		}
		nReady, err := ops.poll(fd, sliceMs)
		if err != nil {
			if errors.Is(err, unix.EINTR) {
				continue
			}
			return nil, err
		}
		if nReady > 0 {
			break
		}
	}

	// The reply and cancellation can become ready during the same poll.
	// Keep ownership here so the deferred cleanup releases the descriptor.
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if !time.Now().Before(deadline) {
		return nil, context.DeadlineExceeded
	}

	bufSize := ops.bufSize
	if bufSize <= 0 {
		bufSize = defaultAndroidRawDNSBufferSize
	}
	response := make([]byte, bufSize)

	// Transfer fd ownership BEFORE calling android_res_nresult, which always closes fd.
	fdOwned = false
	_, n := ops.result(fd, response)
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if n < 0 {
		return nil, unix.Errno(-n)
	}
	if n == 0 {
		return nil, os.ErrInvalid
	}
	if n > len(response) {
		return nil, unix.EMSGSIZE
	}
	return response[:n], nil
}
