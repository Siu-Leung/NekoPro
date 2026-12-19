package outbound

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"strings"
	"time"

	"github.com/enfein/mieru/v3/apis/client"
	"github.com/enfein/mieru/v3/apis/constant"
	"github.com/enfein/mieru/v3/apis/model"
	"github.com/enfein/mieru/v3/pkg/appctl/appctlcommon"
	"github.com/enfein/mieru/v3/pkg/appctl/appctlpb"
	"github.com/enfein/mieru/v3/pkg/protocol"
)

// ErrMieruHandshakeFailure marks a transport-level failure during Mieru SOCKS5
// reply exchange (timeout/EOF) as distinct from an explicit SOCKS5 reply code
// or caller cancellation.
var ErrMieruHandshakeFailure = errors.New("mieru handshake failure")

type mieruHandshakeKey struct{}

// WithMieruHandshakeResult reports the deferred NO_WAIT reply once per stream.
func WithMieruHandshakeResult(ctx context.Context, report func(error)) context.Context {
	return context.WithValue(ctx, mieruHandshakeKey{}, report)
}

// Keep the official configuration validator, mux and wire codecs. The high-level
// client hides the session until after the blocking reply, so own that step here.
// Mieru.mu serializes Start/Stop. The bridge drains pending dials before Stop.
type sessionClient struct {
	client.Client
	mux   *protocol.Mux
	early bool
}

func (c *sessionClient) IsRunning() bool { return c.mux != nil }
func (c *sessionClient) Start() error {
	cfg, err := c.Load()
	if err != nil {
		return err
	}
	mux, err := appctlcommon.NewClientMuxFromProfile(cfg.Profile, cfg.Dialer, cfg.PacketDialer, cfg.Resolver, cfg.DNSConfig)
	if err != nil {
		return err
	}
	c.mux = mux
	c.early = cfg.Profile.GetHandshakeMode() == appctlpb.HandshakeMode_HANDSHAKE_NO_WAIT
	return nil
}
func (c *sessionClient) Stop() error {
	if c.mux != nil {
		c.mux.Close()
		c.mux = nil
	}
	return nil
}
func (c *sessionClient) DialContext(ctx context.Context, addr net.Addr) (net.Conn, error) {
	var dst model.NetAddrSpec
	if err := dst.From(addr); err != nil {
		return nil, err
	}
	req := model.Request{DstAddr: dst.AddrSpec}
	switch {
	case strings.HasPrefix(dst.Network(), "tcp"):
		req.Command = constant.Socks5ConnectCmd
	case strings.HasPrefix(dst.Network(), "udp"):
		req.Command = constant.Socks5UDPAssociateCmd
	default:
		return nil, fmt.Errorf("unsupported network %s", dst.Network())
	}
	var buf bytes.Buffer
	if err := req.WriteToSocks5(&buf); err != nil {
		return nil, err
	}
	conn, err := c.mux.DialContext(ctx)
	if err != nil {
		return nil, err
	}
	if c.early {
		report, _ := ctx.Value(mieruHandshakeKey{}).(func(error))
		return &mieruEarlyConn{Conn: conn, request: buf.Bytes(), report: report}, nil
	}
	if err = exchangeMieruReply(ctx, conn, buf.Bytes()); err != nil {
		_ = conn.Close()
		return nil, err
	}
	return conn, nil
}

// Session.Read samples its deadline only on entry and clears it on return.
// Close just this stream on cancellation, including a stalled partial reply.
func exchangeMieruReply(ctx context.Context, conn net.Conn, payload []byte) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	timeout, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	stop := context.AfterFunc(timeout, func() { _ = conn.Close() })
	var reply model.Response
	_, err := conn.Write(payload)
	if err != nil {
		err = fmt.Errorf("failed to write socks5 connection request to the server: %w", err)
	} else if err = reply.ReadFromSocks5(conn); err != nil {
		if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) || errors.Is(err, context.DeadlineExceeded) ||
			strings.HasSuffix(err.Error(), "TIMEOUT") || strings.HasSuffix(err.Error(), "EOF") {
			err = fmt.Errorf("failed to read socks5 connection response from the server: %w: %w", ErrMieruHandshakeFailure, err)
		} else {
			err = fmt.Errorf("failed to read socks5 connection response from the server: %w", err)
		}
	} else if reply.Reply != constant.Socks5ReplySuccess {
		err = fmt.Errorf("server returned socks5 error code %d", reply.Reply)
	}
	stopped := stop()
	if ctxErr := ctx.Err(); ctxErr != nil {
		if errors.Is(ctxErr, context.DeadlineExceeded) {
			return fmt.Errorf("failed to read socks5 connection response from the server: %w: %w", ErrMieruHandshakeFailure, ctxErr)
		}
		return ctxErr
	}
	if !stopped || timeout.Err() != nil {
		return fmt.Errorf("failed to read socks5 connection response from the server: %w: %w", ErrMieruHandshakeFailure, context.DeadlineExceeded)
	}
	return err
}
