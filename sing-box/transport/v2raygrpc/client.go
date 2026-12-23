package v2raygrpc

import (
	"context"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/tls"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	"golang.org/x/net/http2"
	"google.golang.org/grpc"
	"google.golang.org/grpc/backoff"
	"google.golang.org/grpc/connectivity"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/keepalive"
)

var (
	_ adapter.V2RayClientTransport = (*Client)(nil)
	_ adapter.IdleConnectionKeeper = (*Client)(nil)
)

type Client struct {
	ctx             context.Context
	dialer          N.Dialer
	serverAddr      string
	serviceName     string
	dialOptions     []grpc.DialOption
	conn            atomic.Pointer[grpc.ClientConn]
	connAccess      sync.Mutex
	resetGen        uint64
	resetCtx        context.Context
	resetCancel     context.CancelFunc
	disableKeepIdle atomic.Bool
	activeStreams   atomic.Int64
}

func NewClient(ctx context.Context, dialer N.Dialer, serverAddr M.Socksaddr, options option.V2RayGRPCOptions, tlsConfig tls.Config) (adapter.V2RayClientTransport, error) {
	var dialOptions []grpc.DialOption
	if tlsConfig != nil {
		if len(tlsConfig.NextProtos()) == 0 {
			tlsConfig.SetNextProtos([]string{http2.NextProtoTLS})
		}
		dialer = tls.NewDialer(dialer, tlsConfig)
		dialOptions = append(dialOptions, grpc.WithTransportCredentials(NewTLSTransportCredentials(tlsConfig)))
		if tlsConfig.ServerName() != "" {
			dialOptions = append(dialOptions, grpc.WithAuthority(tlsConfig.ServerName()))
		}
	} else {
		dialOptions = append(dialOptions, grpc.WithTransportCredentials(insecure.NewCredentials()))
	}
	if options.IdleTimeout > 0 {
		dialOptions = append(dialOptions, grpc.WithKeepaliveParams(keepalive.ClientParameters{
			Time:                time.Duration(options.IdleTimeout),
			Timeout:             time.Duration(options.PingTimeout),
			PermitWithoutStream: options.PermitWithoutStream,
		}))
	}
	dialOptions = append(dialOptions, grpc.WithConnectParams(grpc.ConnectParams{
		Backoff: backoff.Config{
			BaseDelay:  500 * time.Millisecond,
			Multiplier: 1.5,
			Jitter:     0.2,
			MaxDelay:   19 * time.Second,
		},
		MinConnectTimeout: 5 * time.Second,
	}))
	dialOptions = append(dialOptions, grpc.WithContextDialer(func(ctx context.Context, server string) (net.Conn, error) {
		return dialer.DialContext(ctx, N.NetworkTCP, M.ParseSocksaddr(server))
	}))
	//nolint:staticcheck
	dialOptions = append(dialOptions, grpc.WithReturnConnectionError())
	return &Client{
		ctx:         ctx,
		dialer:      dialer,
		serverAddr:  serverAddr.String(),
		serviceName: options.ServiceName,
		dialOptions: dialOptions,
	}, nil
}

func (c *Client) connect(ctx context.Context) (*grpc.ClientConn, error) {
	if err := c.ctx.Err(); err != nil {
		return nil, err
	}
	c.connAccess.Lock()
	conn := c.conn.Load()
	if conn != nil && conn.GetState() != connectivity.Shutdown {
		c.connAccess.Unlock()
		return conn, nil
	}
	if c.resetCtx == nil {
		c.resetCtx, c.resetCancel = context.WithCancel(context.Background())
	}
	gen := c.resetGen
	resetCtx := c.resetCtx
	c.connAccess.Unlock()

	if err := ctx.Err(); err != nil {
		return nil, err
	}
	dialCtx, cancelDial := context.WithCancel(ctx)
	stopParent := context.AfterFunc(c.ctx, cancelDial)
	stopReset := context.AfterFunc(resetCtx, cancelDial)
	//nolint:staticcheck
	newConn, err := grpc.DialContext(dialCtx, c.serverAddr, c.dialOptions...)
	stopReset()
	stopParent()
	cancelDial()
	if err != nil {
		if ctxErr := c.ctx.Err(); ctxErr != nil {
			return nil, ctxErr
		}
		if ctxErr := ctx.Err(); ctxErr != nil {
			return nil, ctxErr
		}
		c.connAccess.Lock()
		aborted := c.resetGen != gen
		c.connAccess.Unlock()
		if aborted {
			return nil, net.ErrClosed
		}
		return nil, err
	}

	c.connAccess.Lock()
	if c.resetGen != gen || c.ctx.Err() != nil {
		ctxErr := c.ctx.Err()
		c.connAccess.Unlock()
		_ = newConn.Close()
		if ctxErr != nil {
			return nil, ctxErr
		}
		return nil, net.ErrClosed
	}
	if existing := c.conn.Load(); existing != nil && existing.GetState() != connectivity.Shutdown {
		c.connAccess.Unlock()
		_ = newConn.Close()
		return existing, nil
	}
	c.conn.Store(newConn)
	c.connAccess.Unlock()
	return newConn, nil
}

func (c *Client) DialContext(ctx context.Context) (net.Conn, error) {
	clientConn, err := c.connect(ctx)
	if err != nil {
		return nil, err
	}
	client := NewGunServiceClient(clientConn).(GunServiceCustomNameClient)
	streamCtx, cancel := context.WithCancelCause(context.WithoutCancel(ctx))
	c.activeStreams.Add(1)
	var releaseOnce sync.Once
	releaseStream := func(cause error) {
		cancel(cause)
		releaseOnce.Do(func() {
			if c.activeStreams.Add(-1) == 0 && c.disableKeepIdle.Load() {
				c.CloseIdleConnections()
			}
		})
	}
	stopPropagation := context.AfterFunc(ctx, func() {
		cancel(context.Cause(ctx))
	})
	stream, err := client.TunCustomName(streamCtx, c.serviceName)
	if err != nil {
		stopPropagation()
		releaseStream(err)
		return nil, err
	}
	if !stopPropagation() {
		releaseStream(context.Cause(ctx))
		return nil, context.Cause(ctx)
	}
	return NewGRPCConn(stream, releaseStream), nil
}

func (c *Client) SetKeepIdleConnections(keep bool) {
	c.disableKeepIdle.Store(!keep)
	if !keep {
		c.CloseIdleConnections()
	}
}

func (c *Client) CloseIdleConnections() {
	c.connAccess.Lock()
	var idleConn *grpc.ClientConn
	if c.activeStreams.Load() == 0 {
		idleConn = c.conn.Swap(nil)
	}
	c.connAccess.Unlock()
	if idleConn != nil {
		_ = idleConn.Close()
	}
}

func (c *Client) Close() error {
	c.connAccess.Lock()
	c.resetGen++
	resetCancel := c.resetCancel
	c.resetCtx = nil
	c.resetCancel = nil
	conn := c.conn.Swap(nil)
	c.connAccess.Unlock()
	if resetCancel != nil {
		resetCancel()
	}
	if conn != nil {
		return conn.Close()
	}
	return nil
}
