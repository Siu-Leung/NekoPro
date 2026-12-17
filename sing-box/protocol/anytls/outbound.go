package anytls

import (
	"context"
	"net"
	"os"
	"sync"
	"sync/atomic"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/tls"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/common/uot"

	anytls "github.com/anytls/sing-anytls"
	"github.com/anytls/sing-anytls/session"
)

func RegisterOutbound(registry *outbound.Registry) {
	outbound.Register[option.AnyTLSOutboundOptions](registry, C.TypeAnyTLS, NewOutbound)
}

var (
	_ adapter.OutboundWithMultiplex   = (*Outbound)(nil)
	_ adapter.InterfaceUpdateListener = (*Outbound)(nil)
	_ adapter.IdleConnectionKeeper    = (*Outbound)(nil)
)

type Outbound struct {
	outbound.Adapter
	ctx             context.Context
	dialer          tls.Dialer
	server          M.Socksaddr
	tlsConfig       tls.Config
	clientOptions   anytls.ClientConfig
	clientAccess    sync.RWMutex
	client          *anytls.Client
	clientMetadata  string
	sessionClient   *session.Client
	closed          bool
	disableKeepIdle atomic.Bool
	closeState      *outboundCloseState
	closeClient     func(*anytls.Client) error
	uotClient       *uot.Client
	logger          log.ContextLogger
}

type outboundCloseState struct {
	done chan struct{}
	err  error
}

func NewOutbound(ctx context.Context, router adapter.Router, logger log.ContextLogger, tag string, options option.AnyTLSOutboundOptions) (adapter.Outbound, error) {
	outbound := &Outbound{
		Adapter: outbound.NewAdapterWithDialerOptions(C.TypeAnyTLS, tag, []string{N.NetworkTCP, N.NetworkUDP}, options.DialerOptions),
		ctx:     ctx,
		server:  options.ServerOptions.Build(),
		logger:  logger,
	}
	if options.TLS == nil || !options.TLS.Enabled {
		return nil, C.ErrTLSRequired
	}
	// TCP Fast Open is incompatible with anytls because TFO creates a lazy connection
	// that only establishes on first write. The lazy connection returns an empty address
	// before establishment, but anytls SOCKS wrapper tries to access the remote address
	// during handshake, causing a null pointer dereference crash.
	if options.DialerOptions.TCPFastOpen {
		return nil, E.New("tcp_fast_open is not supported with anytls outbound")
	}

	tlsConfig, err := tls.NewClientWithOptions(tls.ClientOptions{
		Context:        ctx,
		Logger:         logger,
		ServerAddress:  options.Server,
		Options:        common.PtrValueOrDefault(options.TLS),
		DomainResolver: options.DomainResolver,
	})
	if err != nil {
		return nil, err
	}
	outbound.tlsConfig = tlsConfig

	outboundDialer, err := dialer.NewWithOptions(dialer.Options{
		Context:        ctx,
		Options:        options.DialerOptions,
		RemoteIsDomain: options.ServerIsDomain(),
	})
	if err != nil {
		return nil, err
	}

	outbound.dialer = tls.NewDialer(outboundDialer, tlsConfig)

	outbound.clientOptions = anytls.ClientConfig{
		Password:                 options.Password,
		IdleSessionCheckInterval: options.IdleSessionCheckInterval.Build(),
		IdleSessionTimeout:       options.IdleSessionTimeout.Build(),
		MinIdleSession:           options.MinIdleSession,
		DialOut:                  outbound.dialOut,
		Logger:                   logger,
	}
	outbound.clientMetadata = options.ClientMetadata
	return outbound, nil
}

func (h *Outbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage != adapter.StartStateInitialize {
		return nil
	}
	client, err := anytls.NewClient(h.ctx, h.clientOptions)
	if err != nil {
		return err
	}
	h.clientAccess.Lock()
	h.client = client
	if h.clientMetadata != "" {
		h.sessionClient = sessionClientOf(client)
	}
	h.closed = false
	h.closeState = nil
	h.clientAccess.Unlock()
	if scope != nil {
		scope.Add(h.Close)
	}
	h.uotClient = &uot.Client{
		Dialer:  anytlsDialer(h.createProxy),
		Version: uot.Version,
	}
	return nil
}

func (h *Outbound) Close() error {
	h.clientAccess.Lock()
	if h.closed {
		state := h.closeState
		h.clientAccess.Unlock()
		if state != nil {
			<-state.done
			return state.err
		}
		return nil
	}
	h.closed = true
	state := &outboundCloseState{done: make(chan struct{})}
	h.closeState = state
	client := h.client
	h.client = nil
	h.sessionClient = nil
	closeClient := h.closeClient
	h.clientAccess.Unlock()

	defer close(state.done)
	if client != nil {
		if closeClient != nil {
			state.err = closeClient(client)
		} else {
			state.err = client.Close()
		}
	}
	return state.err
}

func (h *Outbound) SetKeepIdleConnections(keep bool) {
	h.disableKeepIdle.Store(!keep)
	if !keep {
		h.CloseIdleConnections()
	}
}

func (h *Outbound) CloseIdleConnections() {
	h.clientAccess.Lock()
	if h.closed || h.client == nil {
		h.clientAccess.Unlock()
		return
	}
	oldClient := h.client
	h.client = nil
	h.sessionClient = nil
	closeClient := h.closeClient
	h.clientAccess.Unlock()
	if closeClient != nil {
		_ = closeClient(oldClient)
	} else {
		_ = oldClient.Close()
	}
}

func (h *Outbound) InterfaceUpdated(ctx context.Context) {
	h.clientAccess.Lock()
	if h.closed || h.client == nil {
		h.clientAccess.Unlock()
		return
	}
	oldClient := h.client
	newClient, err := anytls.NewClient(h.ctx, h.clientOptions)
	if err != nil {
		h.client = nil
		h.sessionClient = nil
		h.clientAccess.Unlock()
		h.logger.WarnContext(ctx, "recreate anytls client after interface update: ", err)
		_ = oldClient.Close()
		return
	}
	h.client = newClient
	if h.clientMetadata != "" {
		h.sessionClient = sessionClientOf(newClient)
	} else {
		h.sessionClient = nil
	}
	h.clientAccess.Unlock()
	_ = oldClient.Close()
}

func (h *Outbound) ensureClient() (*anytls.Client, *session.Client, error) {
	h.clientAccess.RLock()
	client := h.client
	sessionClient := h.sessionClient
	closed := h.closed
	h.clientAccess.RUnlock()
	if closed {
		return nil, nil, net.ErrClosed
	}
	if client != nil {
		return client, sessionClient, nil
	}
	h.clientAccess.Lock()
	defer h.clientAccess.Unlock()
	if h.closed {
		return nil, nil, net.ErrClosed
	}
	if h.client != nil {
		return h.client, h.sessionClient, nil
	}
	newClient, err := anytls.NewClient(h.ctx, h.clientOptions)
	if err != nil {
		return nil, nil, err
	}
	h.client = newClient
	if h.clientMetadata != "" {
		h.sessionClient = sessionClientOf(newClient)
	} else {
		h.sessionClient = nil
	}
	return h.client, h.sessionClient, nil
}

func (h *Outbound) createProxy(ctx context.Context, destination M.Socksaddr) (net.Conn, error) {
	client, sessionClient, err := h.ensureClient()
	if err != nil {
		return nil, err
	}
	if sessionClient == nil {
		return client.CreateProxy(ctx, destination)
	}
	conn, err := sessionClient.CreateStream(ctx)
	if err != nil {
		return nil, err
	}
	h.rewriteClientMetadata(conn)
	err = M.SocksaddrSerializer.WriteAddrPort(conn, destination)
	if err != nil {
		conn.Close()
		return nil, err
	}
	return conn, nil
}

type anytlsDialer func(ctx context.Context, destination M.Socksaddr) (net.Conn, error)

func (d anytlsDialer) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	return d(ctx, destination)
}

func (d anytlsDialer) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, os.ErrInvalid
}

func (h *Outbound) dialOut(ctx context.Context) (net.Conn, error) {
	return h.dialer.DialTLSContext(adapter.ContextForMultiplexSession(ctx), h.server)
}

func (h *Outbound) MultiplexEnabled() bool {
	return true
}

func (h *Outbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = h.Tag()
	metadata.Destination = destination
	switch N.NetworkName(network) {
	case N.NetworkTCP:
		h.logger.InfoContext(ctx, "outbound connection to ", destination)
		return h.createProxy(ctx, destination)
	case N.NetworkUDP:
		h.logger.InfoContext(ctx, "outbound UoT packet connection to ", destination)
		return h.uotClient.DialContext(ctx, network, destination)
	}
	return nil, os.ErrInvalid
}

func (h *Outbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = h.Tag()
	metadata.Destination = destination
	h.logger.InfoContext(ctx, "outbound UoT packet connection to ", destination)
	return h.uotClient.ListenPacket(ctx, destination)
}
