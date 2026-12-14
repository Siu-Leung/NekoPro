package group

import (
	"context"
	"net"
	"os"
	"sync"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/nekoutils"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

type stubOutbound struct {
	outbound.Adapter
}

func newStubOutbound(tag string) adapter.Outbound {
	return &stubOutbound{
		Adapter: outbound.NewAdapter(C.TypeDirect, tag, []string{N.NetworkTCP, N.NetworkUDP}, nil),
	}
}

func (s *stubOutbound) DialContext(context.Context, string, M.Socksaddr) (net.Conn, error) {
	return nil, os.ErrInvalid
}

func (s *stubOutbound) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	return nil, os.ErrInvalid
}

type stubOutboundManager struct {
	adapter.OutboundManager
	items map[string]adapter.Outbound
}

func (m *stubOutboundManager) Outbound(tag string) (adapter.Outbound, bool) {
	out, ok := m.items[tag]
	return out, ok
}

func TestSelectorConcurrentSelectAndSelectedTagRace(t *testing.T) {
	mgr := &stubOutboundManager{
		items: map[string]adapter.Outbound{
			"node-a": newStubOutbound("node-a"),
			"node-b": newStubOutbound("node-b"),
			"node-c": newStubOutbound("node-c"),
		},
	}
	ctx := service.ContextWithDefaultRegistry(context.Background())
	service.MustRegister[adapter.OutboundManager](ctx, mgr)

	var callbackMu sync.Mutex
	var observedCallbacks []string
	prevHook := nekoutils.Selector_OnProxySelected
	nekoutils.Selector_OnProxySelected = func(selectorTag, selectedTag string) {
		if selectorTag == "proxy" {
			callbackMu.Lock()
			observedCallbacks = append(observedCallbacks, selectedTag)
			callbackMu.Unlock()
		}
	}
	t.Cleanup(func() {
		nekoutils.Selector_OnProxySelected = prevHook
	})

	selAdapter, err := NewSelector(ctx, nil, log.NewNOPFactory().Logger(), "proxy", option.SelectorOutboundOptions{
		Outbounds: []string{"node-a", "node-b", "node-c"},
		Default:   "node-a",
	})
	if err != nil {
		t.Fatalf("NewSelector: %v", err)
	}
	sel := selAdapter.(*Selector)
	var scope adapter.Scope
	if err := sel.Start(adapter.StartStateStart, &scope); err != nil {
		t.Fatalf("Start: %v", err)
	}
	if got := sel.Selected("tcp").Tag(); got != "node-a" {
		t.Fatalf("initial Selected = %q, want node-a", got)
	}

	var wg sync.WaitGroup
	tags := []string{"node-a", "node-b", "node-c"}
	for w := 0; w < 4; w++ {
		wg.Add(1)
		go func(offset int) {
			defer wg.Done()
			for i := 0; i < 60; i++ {
				tag := tags[(i+offset)%len(tags)]
				if !sel.SelectOutbound(tag) {
					t.Errorf("SelectOutbound(%q) returned false", tag)
				}
				_ = sel.Selected("tcp").Tag()
			}
		}(w)
	}
	wg.Wait()

	if !sel.SelectOutbound("node-c") {
		t.Fatal("final SelectOutbound(node-c) returned false")
	}
	if got := sel.Selected("tcp").Tag(); got != "node-c" {
		t.Fatalf("final Selected = %q, want node-c", got)
	}
	callbackMu.Lock()
	count := len(observedCallbacks)
	callbackMu.Unlock()
	if count == 0 {
		t.Fatal("expected Selector_OnProxySelected callbacks during switches")
	}
}

type onInterrupt func()

func (f onInterrupt) Close() error { f(); return nil }

func TestSelectorSwitchCannotInterruptNewGeneration(t *testing.T) {
	a, b := newStubOutbound("a"), newStubOutbound("b")
	ctx := service.ContextWithDefaultRegistry(context.Background())
	service.MustRegister[adapter.OutboundManager](ctx, &stubOutboundManager{items: map[string]adapter.Outbound{"a": a, "b": b}})
	o, err := NewSelector(ctx, nil, log.NewNOPFactory().Logger(), "proxy", option.SelectorOutboundOptions{Outbounds: []string{"a", "b"}, InterruptExistConnections: true})
	if err != nil {
		t.Fatal(err)
	}
	s := o.(*Selector)
	if err = s.Start(adapter.StartStateStart, &adapter.Scope{}); err != nil {
		t.Fatal(err)
	}
	_, _, pending, finish := s.beginDial(ctx)
	defer finish()
	oldClosed, newClosed := false, false
	s.AttachConnection(onInterrupt(func() {
		oldClosed = true
		s.AttachConnection(onInterrupt(func() { newClosed = true }))
	}))
	if !s.SelectOutbound("b") || !oldClosed || newClosed {
		t.Fatal("switch did not isolate old and new connections")
	}
	if pending.Err() == nil {
		t.Fatal("old handshake survived switch")
	}
	if _, ok := s.AttachSelectedConnection(a, onInterrupt(func() {})); ok {
		t.Fatal("old routing decision registered in new generation")
	}
	if !s.SelectOutbound("b") || newClosed {
		t.Fatal("same node was interrupted")
	}
	if !s.SelectOutbound("a") || !newClosed {
		t.Fatal("new connection was not tracked")
	}
}
