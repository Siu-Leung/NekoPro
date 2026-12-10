package transport

import (
	"bytes"
	"context"
	"io"
	"net"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"

	mDNS "github.com/miekg/dns"
)

type countingUDPDialer struct {
	dials atomic.Int32
}

func (d *countingUDPDialer) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	d.dials.Add(1)
	client, server := net.Pipe()
	go func() {
		defer server.Close()
		buf := make([]byte, 4096)
		for {
			n, err := server.Read(buf)
			if err != nil {
				return
			}
			var req mDNS.Msg
			if err := req.Unpack(buf[:n]); err != nil {
				return
			}
			resp := new(mDNS.Msg)
			resp.SetReply(&req)
			raw, err := resp.Pack()
			if err != nil {
				return
			}
			if _, err := server.Write(raw); err != nil {
				return
			}
		}
	}()
	return client, nil
}

func (d *countingUDPDialer) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, net.ErrClosed
}

func TestUDPTransportUpdateUDPSizeCappedAndNoReset(t *testing.T) {
	dialer := &countingUDPDialer{}
	tr := NewUDPRaw(logger.NOP(), dns.NewTransportAdapter("udp", "udp-test", nil), dialer, M.ParseSocksaddrHostPort("127.0.0.1", 53))
	defer tr.multiplexer.Close()

	// Start with a smaller size to verify growth up to 4096 works without resetting live connections.
	tr.udpSize.Store(1232)

	q1 := new(mDNS.Msg).SetQuestion("one.example.", mDNS.TypeA)
	q1.SetEdns0(2048, false)
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	if _, err := tr.Exchange(ctx, q1); err != nil {
		t.Fatalf("first Exchange: %v", err)
	}
	if got := tr.udpSize.Load(); got != 2048 {
		t.Fatalf("udpSize = %d, want 2048", got)
	}
	if got := dialer.dials.Load(); got != 1 {
		t.Fatalf("dials after first exchange = %d, want 1", got)
	}

	// Oversized EDNS0 UDPSize (65535) must cap at 4096 and reuse the live multiplexer connection.
	q2 := new(mDNS.Msg).SetQuestion("two.example.", mDNS.TypeA)
	q2.SetEdns0(65535, false)
	if _, err := tr.Exchange(ctx, q2); err != nil {
		t.Fatalf("second Exchange: %v", err)
	}
	if got := tr.udpSize.Load(); got != maxUDPPayloadBufferBytes {
		t.Fatalf("udpSize = %d, want %d", got, maxUDPPayloadBufferBytes)
	}
	if got := dialer.dials.Load(); got != 1 {
		t.Fatalf("dials after oversized EDNS0 = %d, want 1 (must not reset live multiplexer)", got)
	}
}

func TestReadDNSResponseMessageLimits(t *testing.T) {
	t.Run("valid response succeeds", func(t *testing.T) {
		msg := new(mDNS.Msg).SetQuestion("ok.example.", mDNS.TypeA)
		raw, err := msg.Pack()
		if err != nil {
			t.Fatal(err)
		}
		resp := &http.Response{
			StatusCode:    http.StatusOK,
			ContentLength: int64(len(raw)),
			Body:          io.NopCloser(bytes.NewReader(raw)),
		}
		got, err := ReadDNSResponseMessage(resp)
		if err != nil {
			t.Fatalf("ReadDNSResponseMessage: %v", err)
		}
		if len(got.Question) != 1 || got.Question[0].Name != "ok.example." {
			t.Fatalf("unexpected question: %+v", got.Question)
		}
	})

	t.Run("rejects ContentLength over 65535", func(t *testing.T) {
		resp := &http.Response{
			StatusCode:    http.StatusOK,
			ContentLength: MaxDNSMessageSize + 1,
			Body:          io.NopCloser(bytes.NewReader(nil)),
		}
		_, err := ReadDNSResponseMessage(resp)
		if err == nil || !strings.Contains(err.Error(), "exceeds maximum size") {
			t.Fatalf("err = %v, want exceeds maximum size", err)
		}
	})

	t.Run("rejects chunked body over 65535", func(t *testing.T) {
		oversized := make([]byte, MaxDNSMessageSize+10)
		resp := &http.Response{
			StatusCode:    http.StatusOK,
			ContentLength: -1,
			Body:          io.NopCloser(bytes.NewReader(oversized)),
		}
		_, err := ReadDNSResponseMessage(resp)
		if err == nil || !strings.Contains(err.Error(), "exceeds maximum size") {
			t.Fatalf("err = %v, want exceeds maximum size", err)
		}
	})
}
