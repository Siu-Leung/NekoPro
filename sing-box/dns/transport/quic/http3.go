package quic

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"net/url"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/quic-go"
	"github.com/sagernet/quic-go/http3"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/dns/transport"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	sQUIC "github.com/sagernet/sing-quic"
	"github.com/sagernet/sing/common"
	"github.com/sagernet/sing/common/buf"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	mDNS "github.com/miekg/dns"
)

var (
	_ adapter.DNSTransport         = (*HTTP3Transport)(nil)
	_ adapter.IdleConnectionKeeper = (*HTTP3Transport)(nil)
)

func RegisterHTTP3Transport(registry *dns.TransportRegistry) {
	dns.RegisterTransport[option.RemoteHTTPSDNSServerOptions](registry, C.DNSTypeHTTP3, NewHTTP3)
}

type HTTP3Transport struct {
	dns.TransportAdapter
	logger            logger.ContextLogger
	dialer            N.Dialer
	destination       *url.URL
	headers           http.Header
	serverAddr        M.Socksaddr
	tlsConfig         tls.Config
	disableKeepIdle   atomic.Bool
	transportAccess   sync.Mutex
	transport         *http3.Transport
	transportInFlight map[*http3.Transport]int
	retiredTransports map[*http3.Transport]struct{}
	transportResetAt  time.Time
	explicitResetGen  uint64
}

func NewHTTP3(ctx context.Context, logger log.ContextLogger, tag string, options option.RemoteHTTPSDNSServerOptions) (adapter.DNSTransport, error) {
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
	tlsConfig.SetNextProtos([]string{http3.NextProtoH3})
	_, err = tlsConfig.STDConfig()
	if err != nil {
		return nil, err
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
	err = transport.ApplyDNSQueryPath(&destinationURL, options.Path)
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
	t := &HTTP3Transport{
		TransportAdapter: dns.NewTransportAdapterWithRemoteOptions(C.DNSTypeHTTP3, tag, options.RemoteDNSServerOptions),
		logger:           logger,
		dialer:           transportDialer,
		destination:      &destinationURL,
		headers:          headers,
		serverAddr:       serverAddr,
		tlsConfig:        tlsConfig,
	}
	t.transport = t.newTransport()
	return t, nil
}

func (t *HTTP3Transport) newTransport() *http3.Transport {
	return &http3.Transport{
		QUICConfig: &quic.Config{
			InitialPacketSize: 1200,
			KeepAlivePeriod:   quicDNSKeepAlivePeriod,
		},
		Dial: func(ctx context.Context, _ string, _ *tls.STDConfig, cfg *quic.Config) (*quic.Conn, error) {
			conn, dialErr := t.dialer.DialContext(ctx, N.NetworkUDP, t.serverAddr)
			if dialErr != nil {
				return nil, dialErr
			}
			quicConn, dialErr := sQUIC.DialEarly(ctx, conn, t.tlsConfig, cfg)
			if dialErr != nil {
				conn.Close()
				return nil, dialErr
			}
			// quic-go does not take ownership of the packet conn passed to
			// DialEarly: when the connection ends it only stops reading.
			go func() {
				<-quicConn.Context().Done()
				conn.Close()
			}()
			return quicConn, nil
		},
	}
}

func (t *HTTP3Transport) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage != adapter.StartStateStart {
		return nil
	}
	scope.Add(func() error {
		t.Reset()
		return nil
	})
	return dialer.InitializeDetour(t.dialer)
}

func (t *HTTP3Transport) replaceTransportLocked() *http3.Transport {
	oldTransport := t.transport
	t.transport = t.newTransport()
	t.transportResetAt = time.Now()
	return oldTransport
}

func (t *HTTP3Transport) Reset() {
	t.transportAccess.Lock()
	t.explicitResetGen++
	oldTransport := t.replaceTransportLocked()
	toClose := make([]*http3.Transport, 0, 1+len(t.retiredTransports))
	if oldTransport != nil {
		toClose = append(toClose, oldTransport)
	}
	for retired := range t.retiredTransports {
		toClose = append(toClose, retired)
	}
	t.retiredTransports = nil
	t.transportAccess.Unlock()
	for _, tr := range toClose {
		_ = tr.Close()
	}
}

func (t *HTTP3Transport) SetKeepIdleConnections(keep bool) {
	t.disableKeepIdle.Store(!keep)
	if !keep {
		t.CloseIdleConnections()
	}
}

func (t *HTTP3Transport) CloseIdleConnections() {
	t.transportAccess.Lock()
	toCloseIdle := make([]*http3.Transport, 0, 1+len(t.retiredTransports))
	if t.transport != nil {
		toCloseIdle = append(toCloseIdle, t.transport)
	}
	for retired := range t.retiredTransports {
		toCloseIdle = append(toCloseIdle, retired)
	}
	t.transportAccess.Unlock()
	for _, tr := range toCloseIdle {
		tr.CloseIdleConnections()
	}
}

func (t *HTTP3Transport) retireTransport(usedTransport *http3.Transport, startAt time.Time) {
	if usedTransport == nil {
		return
	}
	t.transportAccess.Lock()
	var oldTransport *http3.Transport
	var closeOldNow bool
	if t.transport == usedTransport && !t.transportResetAt.After(startAt) {
		oldTransport = t.replaceTransportLocked()
		if t.transportInFlight[oldTransport] == 0 {
			delete(t.transportInFlight, oldTransport)
			closeOldNow = true
		} else {
			if t.retiredTransports == nil {
				t.retiredTransports = make(map[*http3.Transport]struct{})
			}
			t.retiredTransports[oldTransport] = struct{}{}
		}
	}
	t.transportAccess.Unlock()
	if oldTransport != nil {
		if closeOldNow {
			_ = oldTransport.Close()
		} else {
			oldTransport.CloseIdleConnections()
		}
	}
}

func (t *HTTP3Transport) releaseInFlight(tr *http3.Transport) {
	t.transportAccess.Lock()
	remaining := 0
	if t.transportInFlight != nil {
		if count := t.transportInFlight[tr]; count > 1 {
			remaining = count - 1
			t.transportInFlight[tr] = remaining
		} else {
			delete(t.transportInFlight, tr)
		}
	}
	_, trackedRetired := t.retiredTransports[tr]
	retired := t.transport != tr
	closeFully := false
	if retired && remaining == 0 {
		delete(t.retiredTransports, tr)
		closeFully = trackedRetired
	}
	t.transportAccess.Unlock()
	if closeFully {
		_ = tr.Close()
		return
	}
	if retired || t.disableKeepIdle.Load() {
		tr.CloseIdleConnections()
	}
}

func isStaleHTTP3Error(err error) bool {
	return errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) || errors.Is(err, net.ErrClosed) || isQUICRetryError(err)
}

func (t *HTTP3Transport) wasExplicitlyReset(startResetGen uint64) bool {
	t.transportAccess.Lock()
	defer t.transportAccess.Unlock()
	return t.explicitResetGen != startResetGen
}

func (t *HTTP3Transport) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	for attempt := 0; attempt < 2; attempt++ {
		startAt := time.Now()
		response, usedTransport, startResetGen, err := t.exchange(ctx, message)
		if err == nil {
			if t.disableKeepIdle.Load() {
				t.CloseIdleConnections()
			}
			return response, nil
		}
		if errors.Is(err, context.DeadlineExceeded) || shouldInvalidateQUICConn(err) {
			t.retireTransport(usedTransport, startAt)
		} else if attempt == 0 && ctx.Err() == nil && isStaleHTTP3Error(err) && !t.wasExplicitlyReset(startResetGen) {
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

func (t *HTTP3Transport) exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, *http3.Transport, uint64, error) {
	exMessage := message.Copy()
	exMessage.Id = 0
	exMessage.Compress = true
	requestBuffer := buf.NewSize(1 + message.Len())
	rawMessage, err := exMessage.PackBuffer(requestBuffer.FreeBytes())
	if err != nil {
		requestBuffer.Release()
		return nil, nil, 0, err
	}
	// Clone into an owned slice before releasing requestBuffer so async HTTP/3
	// request body writes never race with pooled buffer reuse on early return.
	payload := bytes.Clone(rawMessage)
	requestBuffer.Release()
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, t.destination.String(), bytes.NewReader(payload))
	if err != nil {
		return nil, nil, 0, err
	}
	request.Header = t.headers.Clone()
	request.Header.Set("Content-Type", transport.MimeType)
	request.Header.Set("Accept", transport.MimeType)
	t.transportAccess.Lock()
	if t.transport == nil {
		t.transport = t.newTransport()
	}
	currentTransport := t.transport
	startResetGen := t.explicitResetGen
	if t.transportInFlight == nil {
		t.transportInFlight = make(map[*http3.Transport]int)
	}
	t.transportInFlight[currentTransport]++
	t.transportAccess.Unlock()
	defer t.releaseInFlight(currentTransport)
	response, err := currentTransport.RoundTrip(request)
	if err != nil {
		return nil, currentTransport, startResetGen, err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return nil, currentTransport, startResetGen, E.New("unexpected status: ", response.Status)
	}
	responseMessage, err := transport.ReadDNSResponseMessage(response)
	return responseMessage, currentTransport, startResetGen, err
}

func (t *HTTP3Transport) ExchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(response *mDNS.Msg, err error)) {
	go func() {
		callback(t.Exchange(ctx, message))
	}()
}
