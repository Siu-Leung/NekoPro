package transport

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common"
	"github.com/sagernet/sing/common/buf"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	sHTTP "github.com/sagernet/sing/protocol/http"

	mDNS "github.com/miekg/dns"
	"golang.org/x/net/http2"
)

const (
	MimeType          = "application/dns-message"
	MaxDNSMessageSize = 65535
)

// ReadDNSResponseMessage reads and unpacks a DoH/DoH3 wire DNS response while
// enforcing the RFC 8484 / RFC 1035 65,535-byte maximum DNS message size.
func ReadDNSResponseMessage(response *http.Response) (*mDNS.Msg, error) {
	if response.ContentLength > MaxDNSMessageSize {
		return nil, E.New("DNS response exceeds maximum size of ", MaxDNSMessageSize, " bytes")
	}
	var (
		rawMessage []byte
		err        error
	)
	if response.ContentLength > 0 {
		responseBuffer := buf.NewSize(int(response.ContentLength))
		defer responseBuffer.Release()
		_, err = responseBuffer.ReadFullFrom(response.Body, int(response.ContentLength))
		if err != nil {
			return nil, err
		}
		rawMessage = responseBuffer.Bytes()
	} else {
		rawMessage, err = io.ReadAll(io.LimitReader(response.Body, MaxDNSMessageSize+1))
		if err != nil {
			return nil, err
		}
		if len(rawMessage) > MaxDNSMessageSize {
			return nil, E.New("DNS response exceeds maximum size of ", MaxDNSMessageSize, " bytes")
		}
	}
	var responseMessage mDNS.Msg
	err = responseMessage.Unpack(rawMessage)
	if err != nil {
		return nil, err
	}
	return &responseMessage, nil
}

var (
	_ adapter.DNSTransport         = (*HTTPSTransport)(nil)
	_ adapter.IdleConnectionKeeper = (*HTTPSTransport)(nil)
)

func RegisterHTTPS(registry *dns.TransportRegistry) {
	dns.RegisterTransport[option.RemoteHTTPSDNSServerOptions](registry, C.DNSTypeHTTPS, NewHTTPS)
}

type HTTPSTransport struct {
	dns.TransportAdapter
	logger           logger.ContextLogger
	dialer           N.Dialer
	destination      *url.URL
	headers          http.Header
	serverAddr       M.Socksaddr
	fallback          *atomic.Bool
	disableKeepIdle   atomic.Bool
	transportAccess   sync.Mutex
	transport         *HTTPSTransportWrapper
	transportInFlight map[*HTTPSTransportWrapper]int
	retiredTransports map[*HTTPSTransportWrapper]struct{}
	transportResetAt  time.Time
	explicitResetGen  uint64
}

func NewHTTPS(ctx context.Context, logger log.ContextLogger, tag string, options option.RemoteHTTPSDNSServerOptions) (adapter.DNSTransport, error) {
	transportDialer, err := dns.NewRemoteDialer(ctx, options.RemoteDNSServerOptions)
	if err != nil {
		return nil, err
	}
	tlsOptions := common.PtrValueOrDefault(options.TLS)
	tlsOptions.Enabled = true
	tlsConfig, err := tls.NewClientWithOptions(tls.ClientOptions{
		Context:        ctx,
		Logger:         logger,
		ServerAddress:  options.Server,
		Options:        tlsOptions,
		DomainResolver: options.DomainResolver,
		DirectResolver: true,
	})
	if err != nil {
		return nil, err
	}
	if len(tlsConfig.NextProtos()) == 0 {
		tlsConfig.SetNextProtos([]string{http2.NextProtoTLS, "http/1.1"})
	}
	headers := options.Headers.Build()
	host := headers.Get("Host")
	if host != "" {
		headers.Del("Host")
	} else {
		if tlsConfig.ServerName() != "" {
			host = tlsConfig.ServerName()
		} else {
			host = options.Server
		}
	}
	destinationAddress := M.ParseSocksaddrHostPort(host, options.ServerPort)
	destinationURL := url.URL{Scheme: "https"}
	if options.ServerPort != 0 && options.ServerPort != 443 {
		destinationURL.Host = destinationAddress.String()
	} else if destinationAddress.IsIPv6() {
		destinationURL.Host = "[" + destinationAddress.AddrString() + "]"
	} else {
		destinationURL.Host = destinationAddress.AddrString()
	}
	err = ApplyDNSQueryPath(&destinationURL, options.Path)
	if err != nil {
		return nil, err
	}
	serverAddr := options.DNSServerAddressOptions.Build()
	if serverAddr.Port == 0 {
		serverAddr.Port = 443
	}
	if !serverAddr.IsValid() {
		return nil, E.New("invalid server address: ", serverAddr)
	}
	return NewHTTPSRaw(
		dns.NewTransportAdapterWithRemoteOptions(C.DNSTypeHTTPS, tag, options.RemoteDNSServerOptions),
		logger,
		transportDialer,
		&destinationURL,
		headers,
		serverAddr,
		tlsConfig,
	), nil
}

// ApplyDNSQueryPath parses an optional DoH/DoH3 path (which may include a `?query`
// suffix such as `/dns-query?token=xyz` or `/?dns=...`), preserving explicit `/`
// root paths while defaulting empty `""` to `/dns-query`.
func ApplyDNSQueryPath(destinationURL *url.URL, path string) error {
	if path == "" {
		path = "/dns-query"
	}
	rawPath, rawQuery, hasQuery := strings.Cut(path, "?")
	if rawPath == "" {
		rawPath = "/dns-query"
	} else if !strings.HasPrefix(rawPath, "/") {
		rawPath = "/" + rawPath
	}
	if err := sHTTP.URLSetPath(destinationURL, rawPath); err != nil {
		return err
	}
	if hasQuery {
		destinationURL.RawQuery = rawQuery
	} else {
		destinationURL.RawQuery = ""
	}
	return nil
}

func NewHTTPSRaw(
	adapter dns.TransportAdapter,
	logger log.ContextLogger,
	dialer N.Dialer,
	destination *url.URL,
	headers http.Header,
	serverAddr M.Socksaddr,
	tlsConfig tls.Config,
) *HTTPSTransport {
	if tlsConfig != nil {
		dialer = tls.NewDialer(dialer, tlsConfig)
	}
	fallback := new(atomic.Bool)
	if destination.Scheme == "http" {
		// plain HTTP DoH used by Tailscale
		fallback.Store(true)
	}
	transport := &HTTPSTransport{
		TransportAdapter: adapter,
		logger:           logger,
		dialer:           dialer,
		destination:      destination,
		headers:          headers,
		serverAddr:       serverAddr,
		fallback:         fallback,
		transport:        NewHTTPSTransportWrapper(dialer, serverAddr, fallback),
	}
	return transport
}

func (t *HTTPSTransport) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage != adapter.StartStateStart {
		return nil
	}
	scope.Add(func() error {
		t.Reset()
		return nil
	})
	return dialer.InitializeDetour(t.dialer)
}

func (t *HTTPSTransport) Reset() {
	if t.destination != nil && t.destination.Scheme == "https" {
		t.fallback.Store(false)
	}
	t.transportAccess.Lock()
	t.explicitResetGen++
	oldTransport := t.replaceTransportLocked()
	toClose := make([]*HTTPSTransportWrapper, 0, 1+len(t.retiredTransports))
	toClose = append(toClose, oldTransport)
	for retired := range t.retiredTransports {
		toClose = append(toClose, retired)
	}
	t.retiredTransports = nil
	t.transportAccess.Unlock()
	for _, transport := range toClose {
		transport.Close()
	}
}

func (t *HTTPSTransport) Close() error {
	t.Reset()
	return nil
}

func (t *HTTPSTransport) SetKeepIdleConnections(keep bool) {
	t.disableKeepIdle.Store(!keep)
	if !keep {
		t.CloseIdleConnections()
	}
}

func (t *HTTPSTransport) CloseIdleConnections() {
	t.transportAccess.Lock()
	toCloseIdle := make([]*HTTPSTransportWrapper, 0, 1+len(t.retiredTransports))
	toCloseIdle = append(toCloseIdle, t.transport)
	for retired := range t.retiredTransports {
		toCloseIdle = append(toCloseIdle, retired)
	}
	t.transportAccess.Unlock()
	for _, transport := range toCloseIdle {
		transport.CloseIdleConnections()
	}
}

func (t *HTTPSTransport) replaceTransportLocked() *HTTPSTransportWrapper {
	oldTransport := t.transport
	t.transport = NewHTTPSTransportWrapper(t.dialer, t.serverAddr, t.fallback)
	t.transportResetAt = time.Now()
	return oldTransport
}

func (t *HTTPSTransport) retireTransport(usedTransport *HTTPSTransportWrapper, startAt time.Time) {
	if usedTransport == nil {
		return
	}
	t.transportAccess.Lock()
	var oldTransport *HTTPSTransportWrapper
	var closeOldNow bool
	if t.transport == usedTransport && !t.transportResetAt.After(startAt) {
		oldTransport = t.replaceTransportLocked()
		if t.transportInFlight[oldTransport] == 0 {
			delete(t.transportInFlight, oldTransport)
			closeOldNow = true
		} else {
			if t.retiredTransports == nil {
				t.retiredTransports = make(map[*HTTPSTransportWrapper]struct{})
			}
			t.retiredTransports[oldTransport] = struct{}{}
		}
	}
	t.transportAccess.Unlock()
	if oldTransport != nil {
		if closeOldNow {
			oldTransport.Close()
		} else {
			oldTransport.CloseIdleConnections()
		}
	}
}

func isStaleDoHConnError(err error) bool {
	if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) || errors.Is(err, net.ErrClosed) {
		return true
	}
	if err == nil {
		return false
	}
	msg := err.Error()
	return strings.Contains(msg, "http2: client conn could not be established") ||
		strings.Contains(msg, "http2: client connection lost") ||
		strings.Contains(msg, "use of closed network connection")
}

func (t *HTTPSTransport) wasExplicitlyReset(startResetGen uint64) bool {
	t.transportAccess.Lock()
	defer t.transportAccess.Unlock()
	return t.explicitResetGen != startResetGen
}

func (t *HTTPSTransport) closeIdleIfRetired(transport *HTTPSTransportWrapper) {
	t.transportAccess.Lock()
	remaining := 0
	if t.transportInFlight != nil {
		if count := t.transportInFlight[transport]; count > 1 {
			remaining = count - 1
			t.transportInFlight[transport] = remaining
		} else {
			delete(t.transportInFlight, transport)
		}
	}
	_, trackedRetired := t.retiredTransports[transport]
	retired := t.transport != transport
	closeFully := false
	if retired && remaining == 0 {
		delete(t.retiredTransports, transport)
		closeFully = trackedRetired
	}
	t.transportAccess.Unlock()
	if closeFully {
		transport.Close()
		return
	}
	if retired || t.disableKeepIdle.Load() {
		transport.CloseIdleConnections()
	}
}

func (t *HTTPSTransport) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	for attempt := 0; attempt < 2; attempt++ {
		startAt := time.Now()
		response, usedTransport, startResetGen, err := t.exchange(ctx, message)
		if err == nil {
			if t.disableKeepIdle.Load() {
				t.CloseIdleConnections()
			}
			return response, nil
		}
		if errors.Is(err, context.DeadlineExceeded) {
			t.retireTransport(usedTransport, startAt)
		} else if attempt == 0 && ctx.Err() == nil && isStaleDoHConnError(err) && !t.wasExplicitlyReset(startResetGen) {
			t.retireTransport(usedTransport, startAt)
			continue
		}
		if t.disableKeepIdle.Load() {
			t.CloseIdleConnections()
		}
		return nil, err
	}
	return nil, context.Canceled
}

func (t *HTTPSTransport) ExchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(response *mDNS.Msg, err error)) {
	go func() {
		callback(t.Exchange(ctx, message))
	}()
}

func (t *HTTPSTransport) exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, *HTTPSTransportWrapper, uint64, error) {
	exMessage := message.Copy()
	exMessage.Id = 0
	exMessage.Compress = true
	requestBuffer := buf.NewSize(1 + message.Len())
	rawMessage, err := exMessage.PackBuffer(requestBuffer.FreeBytes())
	if err != nil {
		requestBuffer.Release()
		return nil, nil, 0, err
	}
	// Clone into an owned slice before releasing requestBuffer so async HTTP/2
	// or HTTP/1.1 body-writer goroutines can never race with sync.Pool reuse
	// when RoundTrip returns early on cancellation, timeout, or early headers.
	payload := bytes.Clone(rawMessage)
	requestBuffer.Release()
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, t.destination.String(), bytes.NewReader(payload))
	if err != nil {
		return nil, nil, 0, err
	}
	request.Header = t.headers.Clone()
	request.Header.Set("Content-Type", MimeType)
	request.Header.Set("Accept", MimeType)
	t.transportAccess.Lock()
	currentTransport := t.transport
	startResetGen := t.explicitResetGen
	if t.transportInFlight == nil {
		t.transportInFlight = make(map[*HTTPSTransportWrapper]int)
	}
	t.transportInFlight[currentTransport]++
	t.transportAccess.Unlock()
	defer t.closeIdleIfRetired(currentTransport)
	response, err := currentTransport.RoundTrip(request)
	if err != nil {
		return nil, currentTransport, startResetGen, err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return nil, currentTransport, startResetGen, E.New("unexpected status: ", response.Status)
	}
	responseMessage, err := ReadDNSResponseMessage(response)
	return responseMessage, currentTransport, startResetGen, err
}
