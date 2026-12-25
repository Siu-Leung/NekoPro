package speedtest

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"sync/atomic"
	"time"
)

const UrlTestStandard_RTT = 0
const UrlTestStandard_Handshake = 1
const UrlTestStandard_FisrtHandshake = 2

const (
	defaultSpeedTestTimeoutMs = 5000
	maxUrlTestDrainBytes      = 64 << 10
)

func UrlTest(client *http.Client, link string, timeout int32, standard int) (int32, error) {
	return UrlTestContext(context.Background(), client, link, timeout, standard)
}

func UrlTestContext(parentCtx context.Context, client *http.Client, link string, timeout int32, standard int) (int32, error) {
	if client == nil {
		return 0, fmt.Errorf("no client")
	}
	defer client.CloseIdleConnections()

	if parentCtx == nil {
		parentCtx = context.Background()
	}
	if timeout <= 0 {
		timeout = defaultSpeedTestTimeoutMs
	}

	client.CheckRedirect = func(req *http.Request, via []*http.Request) error {
		return http.ErrUseLastResponse
	}

	var times int

	switch standard {
	case UrlTestStandard_FisrtHandshake:
		times = 1
	case UrlTestStandard_Handshake:
		times = 2
		if rt, ok := client.Transport.(*http.Transport); ok && rt != nil {
			rt.DisableKeepAlives = true
		}
	case UrlTestStandard_RTT:
		times = 2
	default:
		return 0, errors.New("unknown urltest standard")
	}

	ctx, cancel := context.WithTimeout(parentCtx, time.Duration(timeout)*time.Millisecond)
	defer cancel()

	var hskEnd atomic.Int64
	var timeEnd atomic.Int64

	trace := &httptrace.ClientTrace{
		TLSHandshakeDone: func(cs tls.ConnectionState, err error) {
			hskEnd.Store(time.Now().UnixNano())
		},
		GotFirstResponseByte: func() {
			timeEnd.Store(time.Now().UnixNano())
		},
		WroteHeaders: func() {
			hskEnd.Store(time.Now().UnixNano())
		},
	}

	var timeStart int64
	for i := 0; i < times; i++ {
		hskEnd.Store(0)
		timeEnd.Store(0)

		req, err := http.NewRequestWithContext(httptrace.WithClientTrace(ctx, trace), "GET", link, nil)
		if err != nil {
			return 0, err
		}

		timeStart = time.Now().UnixNano()
		resp, err := client.Do(req)
		if err != nil {
			if resp != nil && resp.Body != nil {
				_ = resp.Body.Close()
			}
			return 0, err
		}
		statusCode := resp.StatusCode
		if resp.Body != nil {
			_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, maxUrlTestDrainBytes))
			_ = resp.Body.Close()
		}
		if statusCode >= 400 {
			return 0, fmt.Errorf("unexpected HTTP status %d", statusCode)
		}
	}

	endNano := timeEnd.Load()
	if endNano == 0 {
		endNano = time.Now().UnixNano()
	}

	startNano := timeStart
	if standard == UrlTestStandard_RTT {
		if h := hskEnd.Load(); h > 0 {
			startNano = h
		}
	}

	elapsedMs := (endNano - startNano) / int64(time.Millisecond)
	if elapsedMs < 0 {
		elapsedMs = 0
	}
	return int32(elapsedMs), nil
}

func TcpPing(address string, timeout int32) (ms int32, err error) {
	if timeout <= 0 {
		timeout = defaultSpeedTestTimeoutMs
	}
	startTime := time.Now()
	c, err := net.DialTimeout("tcp", address, time.Duration(timeout)*time.Millisecond)
	endTime := time.Now()
	if err == nil {
		ms = int32(endTime.Sub(startTime).Milliseconds())
		_ = c.Close()
	}
	return
}
