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
	currentGen      *clientGeneration
	draining        map[*clientGeneration]struct{}
	closed          bool
	disableKeepIdle atomic.Bool
	closeState      *outboundCloseState
	closeClient     func(*anytls.Client) error
	uotClient       *uot.Client
	logger          log.ContextLogger
}

type clientGeneration struct {
	client        *anytls.Client
	sessionClient *session.Client
	streams       int
	retired       bool
	closed        bool
}

type outboundCloseState struct {
	done chan struct{}
	err  error
}

func closeAnyTLSClient(client *anytls.Client, closeFn func(*anytls.Client) error) error {
	if client == nil {
		return nil
	}
	if closeFn != nil {
		return closeFn(client)
	}
	return client.Close()
}

func (h *Outbound) newClientGeneration(client *anytls.Client) *clientGeneration {
	var sc *session.Client
	if h.clientMetadata != "" {
		sc = sessionClientOf(client)
	}
	return &clientGeneration{
		client:        client,
		sessionClient: sc,
	}
}

func (h *Outbound) setCurrentGenLocked(gen *clientGeneration) {
	h.currentGen = gen
	if gen != nil {
		h.client = gen.client
		h.sessionClient = gen.sessionClient
	} else {
		h.client = nil
		h.sessionClient = nil
	}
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
	outbound.uotClient = &uot.Client{
		Dialer:  anytlsDialer(outbound.createProxy),
		Version: uot.Version,
	}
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
	h.setCurrentGenLocked(h.newClientGeneration(client))
	h.draining = nil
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
	var toClose []*anytls.Client
	if h.currentGen != nil {
		h.currentGen.retired = true
		if !h.currentGen.closed {
			h.currentGen.closed = true
			toClose = append(toClose, h.currentGen.client)
		}
	} else if h.client != nil {
		toClose = append(toClose, h.client)
	}
	h.setCurrentGenLocked(nil)
	for gen := range h.draining {
		delete(h.draining, gen)
		if !gen.closed {
			gen.closed = true
			toClose = append(toClose, gen.client)
		}
	}
	closeClient := h.closeClient
	h.clientAccess.Unlock()

	defer close(state.done)
	for _, client := range toClose {
		if err := closeAnyTLSClient(client, closeClient); err != nil && state.err == nil {
			state.err = err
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
	if h.closed {
		h.clientAccess.Unlock()
		return
	}
	if h.currentGen == nil {
		if h.client == nil {
			h.clientAccess.Unlock()
			return
		}
		oldClient := h.client
		h.client = nil
		h.sessionClient = nil
		closeClient := h.closeClient
		h.clientAccess.Unlock()
		_ = closeAnyTLSClient(oldClient, closeClient)
		return
	}
	gen := h.currentGen
	h.setCurrentGenLocked(nil)
	gen.retired = true
	if gen.streams > 0 {
		if h.draining == nil {
			h.draining = make(map[*clientGeneration]struct{})
		}
		h.draining[gen] = struct{}{}
		h.clientAccess.Unlock()
		return
	}
	gen.closed = true
	oldClient := gen.client
	closeClient := h.closeClient
	h.clientAccess.Unlock()
	_ = closeAnyTLSClient(oldClient, closeClient)
}

func (h *Outbound) InterfaceUpdated(ctx context.Context) {
	h.clientAccess.Lock()
	if h.closed || (h.currentGen == nil && h.client == nil && len(h.draining) == 0) {
		h.clientAccess.Unlock()
		return
	}
	var toClose []*anytls.Client
	hadActiveClient := h.currentGen != nil || h.client != nil
	if h.currentGen != nil {
		h.currentGen.retired = true
		if !h.currentGen.closed {
			h.currentGen.closed = true
			toClose = append(toClose, h.currentGen.client)
		}
	} else if h.client != nil {
		toClose = append(toClose, h.client)
	}
	for gen := range h.draining {
		delete(h.draining, gen)
		if !gen.closed {
			gen.closed = true
			toClose = append(toClose, gen.client)
		}
	}
	closeClient := h.closeClient
	if hadActiveClient {
		newClient, err := anytls.NewClient(h.ctx, h.clientOptions)
		if err != nil {
			h.setCurrentGenLocked(nil)
			h.clientAccess.Unlock()
			h.logger.WarnContext(ctx, "recreate anytls client after interface update: ", err)
			for _, c := range toClose {
				_ = closeAnyTLSClient(c, closeClient)
			}
			return
		}
		h.setCurrentGenLocked(h.newClientGeneration(newClient))
	} else {
		h.setCurrentGenLocked(nil)
	}
	h.clientAccess.Unlock()
	for _, c := range toClose {
		_ = closeAnyTLSClient(c, closeClient)
	}
}

func (h *Outbound) acquireClient() (*clientGeneration, error) {
	h.clientAccess.Lock()
	defer h.clientAccess.Unlock()
	if h.closed {
		return nil, net.ErrClosed
	}
	if h.currentGen == nil && h.client != nil {
		h.currentGen = &clientGeneration{
			client:        h.client,
			sessionClient: h.sessionClient,
		}
	}
	if h.currentGen != nil && !h.currentGen.closed && !h.currentGen.retired {
		h.currentGen.streams++
		return h.currentGen, nil
	}
	newClient, err := anytls.NewClient(h.ctx, h.clientOptions)
	if err != nil {
		return nil, err
	}
	gen := h.newClientGeneration(newClient)
	gen.streams = 1
	h.setCurrentGenLocked(gen)
	return gen, nil
}

func (h *Outbound) releaseClientStream(gen *clientGeneration) {
	h.clientAccess.Lock()
	gen.streams--
	var toClose *anytls.Client
	var closeFn func(*anytls.Client) error
	if gen.streams == 0 && !gen.closed {
		if gen.retired {
			gen.closed = true
			delete(h.draining, gen)
			toClose = gen.client
			closeFn = h.closeClient
		} else if h.disableKeepIdle.Load() {
			gen.retired = true
			gen.closed = true
			if h.currentGen == gen {
				h.setCurrentGenLocked(nil)
			}
			toClose = gen.client
			closeFn = h.closeClient
		}
	}
	h.clientAccess.Unlock()
	if toClose != nil {
		_ = closeAnyTLSClient(toClose, closeFn)
	}
}

func (h *Outbound) createProxy(ctx context.Context, destination M.Socksaddr) (net.Conn, error) {
	gen, err := h.acquireClient()
	if err != nil {
		return nil, err
	}
	var conn net.Conn
	if gen.sessionClient == nil {
		conn, err = gen.client.CreateProxy(ctx, destination)
		if err != nil {
			h.releaseClientStream(gen)
			return nil, err
		}
	} else {
		conn, err = gen.sessionClient.CreateStream(ctx)
		if err != nil {
			h.releaseClientStream(gen)
			return nil, err
		}
		h.rewriteClientMetadata(conn)
		err = M.SocksaddrSerializer.WriteAddrPort(conn, destination)
		if err != nil {
			conn.Close()
			h.releaseClientStream(gen)
			return nil, err
		}
	}
	h.clientAccess.RLock()
	forceClosed := h.closed || gen.closed
	h.clientAccess.RUnlock()
	if forceClosed {
		_ = conn.Close()
		h.releaseClientStream(gen)
		return nil, net.ErrClosed
	}
	return &trackedConn{
		Conn:    conn,
		release: sync.OnceFunc(func() { h.releaseClientStream(gen) }),
	}, nil
}

type trackedConn struct {
	net.Conn
	release func()
}

func (c *trackedConn) Close() error {
	defer c.release()
	return c.Conn.Close()
}

func (c *trackedConn) Upstream() any {
	return c.Conn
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
