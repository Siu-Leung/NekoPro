package v2rayhttpupgrade

import (
	std_bufio "bufio"
	"context"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common"
	"github.com/sagernet/sing/common/buf"
	"github.com/sagernet/sing/common/bufio"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	sHTTP "github.com/sagernet/sing/protocol/http"
)

const defaultHTTPUpgradeUserAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

var _ adapter.V2RayClientTransport = (*Client)(nil)

type Client struct {
	dialer     N.Dialer
	serverAddr M.Socksaddr
	requestURL url.URL
	headers    http.Header
	host       string
}

func formatHTTPUpgradeHostPort(rawHost string, port uint16, isTLS bool) string {
	cleanHost := strings.Trim(strings.TrimSpace(rawHost), "[]")
	if port == 0 || (isTLS && port == 443) || (!isTLS && port == 80) {
		if strings.Contains(cleanHost, ":") {
			return "[" + cleanHost + "]"
		}
		return cleanHost
	}
	return net.JoinHostPort(cleanHost, strconv.Itoa(int(port)))
}

func NewClient(ctx context.Context, dialer N.Dialer, serverAddr M.Socksaddr, options option.V2RayHTTPUpgradeOptions, tlsConfig tls.Config) (*Client, error) {
	isTLS := tlsConfig != nil
	if tlsConfig != nil {
		if len(tlsConfig.NextProtos()) == 0 {
			tlsConfig.SetNextProtos([]string{"http/1.1"})
		}
		dialer = tls.NewDialer(dialer, tlsConfig)
	}
	var host string
	if options.Host != "" {
		host = options.Host
	} else if tlsConfig != nil && tlsConfig.ServerName() != "" {
		serverName := M.ParseSocksaddrHostPort(tlsConfig.ServerName(), 0)
		host = formatHTTPUpgradeHostPort(serverName.AddrString(), serverAddr.Port, true)
	} else {
		host = formatHTTPUpgradeHostPort(serverAddr.AddrString(), serverAddr.Port, isTLS)
	}
	var requestURL url.URL
	if !isTLS {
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
	headers := make(http.Header)
	for key, value := range options.Headers {
		canonical := http.CanonicalHeaderKey(key)
		headers[canonical] = append(headers[canonical], value...)
	}
	if hostHdr := headers.Get("Host"); hostHdr != "" {
		headers.Del("Host")
		if options.Host == "" {
			host = hostHdr
		}
	}
	if headers.Get("User-Agent") == "" {
		// Avoid Go-http-client/1.1 which CDN WAFs (e.g. Alibaba Cloud CDN / Cloudflare) block with HTTP 403.
		headers.Set("User-Agent", defaultHTTPUpgradeUserAgent)
	}
	return &Client{
		dialer:     dialer,
		serverAddr: serverAddr,
		requestURL: requestURL,
		headers:    headers,
		host:       host,
	}, nil
}

func (c *Client) DialContext(ctx context.Context) (result net.Conn, err error) {
	conn, err := c.dialer.DialContext(ctx, N.NetworkTCP, c.serverAddr)
	if err != nil {
		return nil, err
	}
	request := &http.Request{
		Method: http.MethodGet,
		URL:    &c.requestURL,
		Header: c.headers.Clone(),
		Host:   c.host,
	}
	request.Header.Set("Connection", "Upgrade")
	request.Header.Set("Upgrade", "websocket")
	ctx, cancel := context.WithTimeout(ctx, C.TCPTimeout)
	defer cancel()
	stop := context.AfterFunc(ctx, func() {
		conn.Close()
	})
	defer func() {
		if !stop() {
			common.Close(result)
			result = nil
			err = ctx.Err()
		}
	}()
	err = request.Write(conn)
	if err != nil {
		conn.Close()
		return nil, err
	}
	bufReader := std_bufio.NewReader(conn)
	response, err := http.ReadResponse(bufReader, request)
	if err != nil {
		conn.Close()
		return nil, err
	}
	if response.StatusCode != 101 ||
		!strings.EqualFold(response.Header.Get("Connection"), "upgrade") ||
		!strings.EqualFold(response.Header.Get("Upgrade"), "websocket") {
		conn.Close()
		response.Body.Close()
		return nil, E.New("v2ray-http-upgrade: unexpected status: ", response.Status)
	}
	if bufReader.Buffered() > 0 {
		buffer := buf.NewSize(bufReader.Buffered())
		_, err = buffer.ReadFullFrom(bufReader, buffer.FreeLen())
		if err != nil {
			buffer.Release()
			conn.Close()
			return nil, err
		}
		return bufio.NewCachedConn(conn, buffer), nil
	}
	return conn, nil
}

func (c *Client) Close() error {
	return nil
}
