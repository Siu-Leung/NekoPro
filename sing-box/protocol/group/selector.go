package group

import (
	"context"
	"io"
	"net"
	"sync"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/interrupt"
	"github.com/sagernet/sing-box/common/urltest"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/nekoutils"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

func RegisterSelector(registry *outbound.Registry) {
	outbound.Register[option.SelectorOutboundOptions](registry, C.TypeSelector, NewSelector)
}

var (
	_ adapter.OutboundGroup = (*Selector)(nil)
	_ adapter.Referrer      = (*Selector)(nil)
)

type Selector struct {
	outbound.Adapter
	ctx                          context.Context
	outbound                     adapter.OutboundManager
	logger                       logger.ContextLogger
	tags                         []string
	defaultTag                   string
	outbounds                    map[string]adapter.Outbound
	selected                     common.TypedValue[adapter.Outbound]
	history                      *urltest.HistoryStorage
	selectionMu                  sync.Mutex
	interruptGroup               *interrupt.Group
	interruptExternalConnections bool
}

func NewSelector(ctx context.Context, router adapter.Router, logger log.ContextLogger, tag string, options option.SelectorOutboundOptions) (adapter.Outbound, error) {
	outbound := &Selector{
		Adapter:                      outbound.NewAdapter(C.TypeSelector, tag, nil, options.Outbounds),
		ctx:                          ctx,
		outbound:                     service.FromContext[adapter.OutboundManager](ctx),
		logger:                       logger,
		tags:                         options.Outbounds,
		defaultTag:                   options.Default,
		outbounds:                    make(map[string]adapter.Outbound),
		history:                      service.PtrFromContext[urltest.HistoryStorage](ctx),
		interruptGroup:               interrupt.NewGroup(),
		interruptExternalConnections: options.InterruptExistConnections,
	}
	if len(outbound.tags) == 0 {
		return nil, E.New("missing tags")
	}
	tagSet := make(map[string]struct{}, len(outbound.tags))
	for _, tag := range outbound.tags {
		_, loaded := tagSet[tag]
		if loaded {
			return nil, E.New("duplicate tag: ", tag)
		}
		tagSet[tag] = struct{}{}
	}
	return outbound, nil
}

func (s *Selector) Network() []string {
	selected := s.selected.Load()
	if selected == nil {
		return []string{N.NetworkTCP, N.NetworkUDP}
	}
	return selected.Network()
}

func (s *Selector) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage != adapter.StartStateStart {
		return nil
	}
	for i, tag := range s.tags {
		detour, loaded := s.outbound.Outbound(tag)
		if !loaded {
			return E.New("outbound ", i, " not found: ", tag)
		}
		s.outbounds[tag] = detour
	}

	if s.Tag() != "" {
		cacheFile := service.FromContext[adapter.CacheFile](s.ctx)
		if cacheFile != nil {
			selected := cacheFile.LoadSelected(s.Tag())
			if selected != "" {
				detour, loaded := s.outbounds[selected]
				if loaded {
					s.selected.Store(detour)
					return nil
				}
			}
		}
	}

	if s.defaultTag != "" {
		detour, loaded := s.outbounds[s.defaultTag]
		if !loaded {
			return E.New("default outbound not found: ", s.defaultTag)
		}
		s.selected.Store(detour)
		return nil
	}

	s.selected.Store(s.outbounds[s.tags[0]])
	return nil
}

func (s *Selector) All() []string {
	return s.tags
}

func (s *Selector) Selected(network string) adapter.Outbound {
	return s.selected.Load()
}

func (s *Selector) AttachConnection(closer io.Closer) func() {
	s.selectionMu.Lock()
	defer s.selectionMu.Unlock()
	return s.interruptGroup.Add(closer, true)
}

// AttachSelectedConnection checks the hop resolved by the router under the
// same lock used to publish a new selection. A late registration must not
// leave an old outbound attached to the new connection group.
func (s *Selector) AttachSelectedConnection(next adapter.Outbound, closer io.Closer) (func(), bool) {
	s.selectionMu.Lock()
	defer s.selectionMu.Unlock()
	if s.interruptExternalConnections && s.selected.Load() != next {
		return nil, false
	}
	return s.interruptGroup.Add(closer, true), true
}

func (s *Selector) References() ([]string, []string) {
	selected := s.selected.Load()
	if selected == nil {
		return s.tags[:1], nil
	}
	return []string{selected.Tag()}, nil
}

func (s *Selector) SelectOutbound(tag string) bool {
	detour, loaded := s.outbounds[tag]
	if !loaded {
		return false
	}
	s.selectionMu.Lock()
	if s.selected.Swap(detour) == detour {
		s.selectionMu.Unlock()
		return true
	}
	// Publish the new connection group with the selected outbound. Cache I/O
	// and closing the previous group must never interrupt newly attached flows.
	old := s.interruptGroup
	s.interruptGroup = interrupt.NewGroup()
	s.selectionMu.Unlock()
	old.Interrupt(s.interruptExternalConnections)
	resetDetourDNSTransports(s.ctx, s.outbound, s.Tag())
	if s.Tag() != "" {
		cacheFile := service.FromContext[adapter.CacheFile](s.ctx)
		if cacheFile != nil {
			err := cacheFile.StoreSelected(s.Tag(), tag)
			if err != nil {
				s.logger.Error("store selected: ", err)
			}
		}
	}
	if s.history != nil {
		s.history.NotifyUpdated()
	}
	if onSelected := nekoutils.Selector_OnProxySelected; onSelected != nil {
		onSelected(s.Tag(), tag)
	}
	return true
}

func dnsTransportUsesOutbound(tr adapter.DNSTransport, targetTag string, outboundManager adapter.OutboundManager) bool {
	if targetTag == "" {
		return false
	}
	referrer, ok := tr.(adapter.Referrer)
	if !ok {
		return false
	}
	outboundTags, _ := referrer.References()
	if len(outboundTags) == 0 {
		return false
	}
	visited := make(map[string]struct{}, len(outboundTags))
	queue := append([]string(nil), outboundTags...)
	for len(queue) > 0 {
		tag := queue[0]
		queue = queue[1:]
		if tag == "" {
			continue
		}
		if tag == targetTag {
			return true
		}
		if _, seen := visited[tag]; seen {
			continue
		}
		visited[tag] = struct{}{}
		if outboundManager == nil {
			continue
		}
		ob, loaded := outboundManager.Outbound(tag)
		if !loaded {
			continue
		}
		if group, isGroup := ob.(adapter.OutboundGroup); isGroup {
			queue = append(queue, group.All()...)
		} else {
			queue = append(queue, ob.Dependencies()...)
		}
	}
	return false
}

func resetDetourDNSTransports(ctx context.Context, outboundManager adapter.OutboundManager, groupTag string) {
	if ctx == nil || groupTag == "" {
		return
	}
	transportManager := service.FromContext[adapter.DNSTransportManager](ctx)
	if transportManager == nil {
		return
	}
	var resetAny bool
	for _, tr := range transportManager.Transports() {
		if dnsTransportUsesOutbound(tr, groupTag, outboundManager) {
			tr.Reset()
			resetAny = true
		}
	}
	if resetAny {
		if dnsRouter := service.FromContext[adapter.DNSRouter](ctx); dnsRouter != nil {
			dnsRouter.ClearCache()
		}
	}
}

type cancelDial func()

func (c cancelDial) Close() error { c(); return nil }

// Attach the pending handshake before releasing the selection lock.
func (s *Selector) beginDial(ctx context.Context) (adapter.Outbound, *interrupt.Group, context.Context, func()) {
	s.selectionMu.Lock()
	defer s.selectionMu.Unlock()
	group := s.interruptGroup
	dialCtx, cancel := context.WithCancel(ctx)
	remove := group.Add(cancelDial(cancel), interrupt.IsExternalConnectionFromContext(ctx))
	return s.selected.Load(), group, dialCtx, func() { remove(); cancel() }
}

func (s *Selector) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	selected, group, dialCtx, finish := s.beginDial(ctx)
	defer finish()
	conn, err := selected.DialContext(dialCtx, network, destination)
	if err != nil {
		return nil, err
	}
	external := interrupt.IsExternalConnectionFromContext(ctx)
	s.selectionMu.Lock()
	if group != s.interruptGroup && (!external || s.interruptExternalConnections) {
		s.selectionMu.Unlock()
		_ = conn.Close()
		return nil, net.ErrClosed
	}
	defer s.selectionMu.Unlock()
	return group.NewConn(conn, external), nil
}

func (s *Selector) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	selected, group, dialCtx, finish := s.beginDial(ctx)
	defer finish()
	conn, err := selected.ListenPacket(dialCtx, destination)
	if err != nil {
		return nil, err
	}
	external := interrupt.IsExternalConnectionFromContext(ctx)
	s.selectionMu.Lock()
	if group != s.interruptGroup && (!external || s.interruptExternalConnections) {
		s.selectionMu.Unlock()
		_ = conn.Close()
		return nil, net.ErrClosed
	}
	defer s.selectionMu.Unlock()
	return group.NewPacketConn(conn, external), nil
}

func RealTag(detour adapter.Outbound, network string) string {
	for {
		group, isGroup := detour.(adapter.OutboundGroup)
		if !isGroup {
			return detour.Tag()
		}
		detour = group.Selected(network)
		if detour == nil {
			return ""
		}
	}
}
