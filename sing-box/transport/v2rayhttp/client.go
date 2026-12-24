package v2rayhttp

import (
	"context"
	"io"
	"math/rand"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/url"
	"os"
	"strings"
	"sync/atomic"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	sHTTP "github.com/sagernet/sing/protocol/http"

	"golang.org/x/net/http2"
)

const defaultV2RayHTTPUserAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

var _ adapter.V2RayMultiplexClientTransport = (*Client)(nil)

type Client struct {
	ctx           context.Context
	dialer        N.Dialer
	serverAddr    M.Socksaddr
	tlsServerName string
	transport     common.TypedValue[http.RoundTripper]
	http2         bool
	requestURL    url.URL
	host          []string
	method        string
	headers       http.Header
	closeIdle     atomic.Bool
}

func formatH2AuthorityHost(rawHost string) string {
	clean := strings.Trim(strings.TrimSpace(rawHost), "[]")
	if clean == "" {
		return ""
	}
	if strings.Contains(clean, ":") {
		return "[" + clean + "]"
	}
	return clean
}

func NewClient(ctx context.Context, dialer N.Dialer, serverAddr M.Socksaddr, options option.V2RayHTTPOptions, tlsConfig tls.Config) (adapter.V2RayClientTransport, error) {
	var transport http.RoundTripper
	var tlsServerName string
	if tlsConfig == nil {
		transport = &http.Transport{
			DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
				return dialer.DialContext(ctx, network, M.ParseSocksaddr(addr))
			},
		}
	} else {
		tlsServerName = strings.TrimSpace(tlsConfig.ServerName())
		if len(tlsConfig.NextProtos()) == 0 {
			tlsConfig.SetNextProtos([]string{http2.NextProtoTLS})
		}
		tlsDialer := tls.NewDialer(dialer, tlsConfig)
		transport = &http2.Transport{
			ReadIdleTimeout: time.Duration(options.IdleTimeout),
			PingTimeout:     time.Duration(options.PingTimeout),
			DialTLSContext: func(ctx context.Context, network, addr string, cfg *tls.STDConfig) (net.Conn, error) {
				return tlsDialer.DialTLSContext(adapter.ContextForMultiplexSession(ctx), M.ParseSocksaddr(addr))
			},
		}
	}
	if options.Method == "" {
		options.Method = http.MethodPut
	}
	var requestURL url.URL
	if tlsConfig == nil {
		requestURL.Scheme = "http"
	} else {
		requestURL.Scheme = "https"
	}
	requestURL.Host = serverAddr.String()
	pathPart, rawQuery, _ := strings.Cut(options.Path, "?")
	err := sHTTP.URLSetPath(&requestURL, pathPart)
	if err != nil {
		return nil, E.Cause(err, "parse path")
	}
	requestURL.RawQuery = rawQuery
	if !strings.HasPrefix(requestURL.Path, "/") {
		requestURL.Path = "/" + requestURL.Path
		if requestURL.RawPath != "" && !strings.HasPrefix(requestURL.RawPath, "/") {
			requestURL.RawPath = "/" + requestURL.RawPath
		}
	}
	headers := options.Headers.Build()
	if headers == nil {
		headers = make(http.Header)
	}
	if headers.Get("User-Agent") == "" {
		headers.Set("User-Agent", defaultV2RayHTTPUserAgent)
	}
	client := &Client{
		ctx:           ctx,
		dialer:        dialer,
		serverAddr:    serverAddr,
		tlsServerName: tlsServerName,
		requestURL:    requestURL,
		host:          options.Host,
		method:        options.Method,
		headers:       headers,
		http2:         tlsConfig != nil,
	}
	client.transport.Store(transport)
	return client, nil
}

func (c *Client) DialContext(ctx context.Context) (net.Conn, error) {
	if !c.http2 {
		return c.dialHTTP(ctx)
	} else {
		return c.dialHTTP2(ctx)
	}
}

func (c *Client) dialHTTP(ctx context.Context) (net.Conn, error) {
	conn, err := c.dialer.DialContext(ctx, N.NetworkTCP, c.serverAddr)
	if err != nil {
		return nil, err
	}

	request := &http.Request{
		Method: c.method,
		URL:    &c.requestURL,
		Header: c.headers.Clone(),
	}
	switch hostLen := len(c.host); hostLen {
	case 0:
		if c.serverAddr.IsIPv6() {
			request.Host = "[" + c.serverAddr.AddrString() + "]"
		} else {
			request.Host = c.serverAddr.AddrString()
		}
	case 1:
		request.Host = c.host[0]
	default:
		request.Host = c.host[rand.Intn(hostLen)]
	}

	return NewHTTP1Conn(conn, request), nil
}

func (c *Client) defaultHTTP2Authority() string {
	if sniHost := formatH2AuthorityHost(c.tlsServerName); sniHost != "" {
		return sniHost
	}
	if addrHost := formatH2AuthorityHost(c.serverAddr.AddrString()); addrHost != "" {
		return addrHost
	}
	return "www.example.com"
}

func (c *Client) dialHTTP2(ctx context.Context) (net.Conn, error) {
	pipeInReader, pipeInWriter := io.Pipe()
	requestCtx, cancel := context.WithCancel(context.WithoutCancel(ctx))
	request := &http.Request{
		Method: c.method,
		Body:   pipeInReader,
		URL:    &c.requestURL,
		Header: c.headers.Clone(),
	}
	request = request.WithContext(requestCtx)
	switch hostLen := len(c.host); hostLen {
	case 0:
		request.Host = c.defaultHTTP2Authority()
	case 1:
		request.Host = c.host[0]
	default:
		request.Host = c.host[rand.Intn(hostLen)]
	}
	conn := NewLateHTTPConn(pipeInWriter, cancel)
	keepSession := adapter.KeepSessionFromContext(ctx)
	handshakeTimeout := C.TCPTimeout
	if deadline, hasDeadline := ctx.Deadline(); hasDeadline {
		handshakeTimeout = time.Until(deadline)
	}
	var handshakeTimedOut atomic.Bool
	handshakeTimer := time.AfterFunc(handshakeTimeout, func() {
		handshakeTimedOut.Store(true)
		cancel()
	})
	conn.onClose = func() {
		handshakeTimer.Stop()
		if c.closeIdle.Load() && !keepSession {
			CloseIdleConnections(c.transport.Load())
		}
	}
	request = request.WithContext(httptrace.WithClientTrace(requestCtx, &httptrace.ClientTrace{
		WroteHeaders: func() {
			handshakeTimer.Stop()
		},
	}))
	go func() {
		response, err := c.transport.Load().RoundTrip(request)
		handshakeTimer.Stop()
		if err != nil {
			if handshakeTimedOut.Load() {
				err = os.ErrDeadlineExceeded
			}
			pipeInReader.CloseWithError(err)
			conn.Setup(nil, err)
		} else if response.StatusCode != 200 {
			response.Body.Close()
			err = E.New("v2ray-http: unexpected status: ", response.Status)
			pipeInReader.CloseWithError(err)
			conn.Setup(nil, err)
		} else {
			conn.Setup(response.Body, nil)
		}
	}()
	return conn, nil
}

func (c *Client) MultiplexEnabled() bool {
	return c.http2
}

func (c *Client) SetKeepIdleConnections(keep bool) {
	c.closeIdle.Store(!keep)
	if !keep {
		c.CloseIdleConnections()
	}
}

func (c *Client) CloseIdleConnections() {
	CloseIdleConnections(c.transport.Load())
}

func (c *Client) Close() error {
	c.transport.Store(ResetTransport(c.transport.Load()))
	return nil
}
