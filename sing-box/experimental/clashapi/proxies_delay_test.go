package clashapi

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/urltest"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/group"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

type testDialerOutbound struct {
	outbound.Adapter
	dials  atomic.Int32
	dialFn func(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error)
}

func newTestDialerOutbound(tag string, dialFn func(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error)) *testDialerOutbound {
	return &testDialerOutbound{
		Adapter: outbound.NewAdapter(C.TypeSOCKS, tag, []string{N.NetworkTCP, N.NetworkUDP}, nil),
		dialFn:  dialFn,
	}
}

func (o *testDialerOutbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	o.dials.Add(1)
	return o.dialFn(ctx, network, destination)
}

func (o *testDialerOutbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, net.ErrClosed
}

type fakeDelayOutboundManager struct {
	adapter.OutboundManager
	list  []adapter.Outbound
	byTag map[string]adapter.Outbound
	def   adapter.Outbound
}

func newFakeDelayOutboundManager(def adapter.Outbound, list ...adapter.Outbound) *fakeDelayOutboundManager {
	byTag := make(map[string]adapter.Outbound, len(list))
	for _, ob := range list {
		byTag[ob.Tag()] = ob
	}
	return &fakeDelayOutboundManager{
		list:  list,
		byTag: byTag,
		def:   def,
	}
}

func (m *fakeDelayOutboundManager) Outbounds() []adapter.Outbound {
	return m.list
}

func (m *fakeDelayOutboundManager) Outbound(tag string) (adapter.Outbound, bool) {
	ob, ok := m.byTag[tag]
	return ob, ok
}

func (m *fakeDelayOutboundManager) Default() adapter.Outbound {
	return m.def
}

func TestGetProxyDelayImmutableLeafAttributionAcrossSelectorSwitch(t *testing.T) {
	setupEnv := func(t *testing.T, targetAddr string) (*Server, http.Handler, *group.Selector, *testDialerOutbound, *testDialerOutbound, *urltest.HistoryStorage) {
		t.Helper()
		targetDial := func(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, network, targetAddr)
		}
		ctx := service.ContextWithDefaultRegistry(context.Background())
		history := urltest.NewHistoryStorage()
		service.MustRegisterPtr(ctx, history)

		nodeA := newTestDialerOutbound("node-a", targetDial)
		nodeB := newTestDialerOutbound("node-b", targetDial)

		mgr := newFakeDelayOutboundManager(nodeA, nodeA, nodeB)
		service.MustRegister[adapter.OutboundManager](ctx, mgr)

		selAdapter, err := group.NewSelector(ctx, nil, log.NewNOPFactory().Logger(), "Proxy", option.SelectorOutboundOptions{
			Outbounds:                 []string{"node-a", "node-b"},
			Default:                   "node-a",
			InterruptExistConnections: true,
		})
		if err != nil {
			t.Fatalf("NewSelector: %v", err)
		}
		selector := selAdapter.(*group.Selector)
		if err := selector.Start(adapter.StartStateStart, nil); err != nil {
			t.Fatalf("selector.Start: %v", err)
		}
		mgr.list = append(mgr.list, selector)
		mgr.byTag[selector.Tag()] = selector

		srv := &Server{
			ctx:            ctx,
			outbound:       mgr,
			urlTestHistory: history,
			logger:         log.NewNOPFactory().Logger(),
		}
		return srv, proxyRouter(srv, nil), selector, nodeA, nodeB, history
	}

	t.Run("success attributes delay to pinned leaf A when selector switches A to B mid-flight", func(t *testing.T) {
		inFlight := make(chan struct{})
		proceed := make(chan struct{})
		targetSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			close(inFlight)
			<-proceed
			w.WriteHeader(http.StatusNoContent)
		}))
		defer targetSrv.Close()

		_, router, selector, nodeA, nodeB, history := setupEnv(t, targetSrv.Listener.Addr().String())

		existingB := &adapter.URLTestHistory{Time: time.Unix(1700000000, 0), Delay: 777}
		history.StoreURLTestHistory("node-b", existingB)

		rec := httptest.NewRecorder()
		req := httptest.NewRequest(http.MethodGet, "/Proxy/delay?url=http://cp.cloudflare.com/generate_204&timeout=5000", nil)
		done := make(chan struct{})
		go func() {
			defer close(done)
			router.ServeHTTP(rec, req)
		}()

		<-inFlight
		if !selector.SelectOutbound("node-b") {
			t.Fatal("SelectOutbound(node-b) returned false")
		}
		if got := selector.Selected(N.NetworkTCP).Tag(); got != "node-b" {
			t.Fatalf("selector selected = %q, want node-b", got)
		}
		close(proceed)
		<-done

		if rec.Code != http.StatusOK {
			t.Fatalf("status = %d, want 200 (body=%s)", rec.Code, rec.Body.String())
		}
		histA := history.LoadURLTestHistory("node-a")
		if histA == nil || histA.Delay == 0 {
			t.Fatalf("expected delay recorded on node-a, got %+v", histA)
		}
		histB := history.LoadURLTestHistory("node-b")
		if histB == nil || histB.Delay != 777 {
			t.Fatalf("expected node-b history untouched (777), got %+v", histB)
		}
		if nodeA.dials.Load() != 1 || nodeB.dials.Load() != 0 {
			t.Fatalf("dials: node-a=%d node-b=%d, want 1 and 0", nodeA.dials.Load(), nodeB.dials.Load())
		}
	})

	t.Run("failure deletes history on pinned leaf A and leaves leaf B untouched when selector switches A to B mid-flight", func(t *testing.T) {
		inFlight := make(chan struct{})
		proceed := make(chan struct{})
		targetSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			close(inFlight)
			<-proceed
			hj, ok := w.(http.Hijacker)
			if !ok {
				t.Error("ResponseWriter does not support Hijacker")
				return
			}
			conn, _, err := hj.Hijack()
			if err == nil {
				_ = conn.Close()
			}
		}))
		defer targetSrv.Close()

		_, router, selector, nodeA, nodeB, history := setupEnv(t, targetSrv.Listener.Addr().String())

		history.StoreURLTestHistory("node-a", &adapter.URLTestHistory{Time: time.Unix(1700000000, 0), Delay: 111})
		history.StoreURLTestHistory("node-b", &adapter.URLTestHistory{Time: time.Unix(1700000000, 0), Delay: 888})

		rec := httptest.NewRecorder()
		req := httptest.NewRequest(http.MethodGet, "/Proxy/delay?url=http://cp.cloudflare.com/generate_204&timeout=5000", nil)
		done := make(chan struct{})
		go func() {
			defer close(done)
			router.ServeHTTP(rec, req)
		}()

		<-inFlight
		if !selector.SelectOutbound("node-b") {
			t.Fatal("SelectOutbound(node-b) returned false")
		}
		close(proceed)
		<-done

		if rec.Code != http.StatusServiceUnavailable {
			t.Fatalf("status = %d, want 503 (body=%s)", rec.Code, rec.Body.String())
		}
		if histA := history.LoadURLTestHistory("node-a"); histA != nil {
			t.Fatalf("expected node-a history deleted on error, got %+v", histA)
		}
		histB := history.LoadURLTestHistory("node-b")
		if histB == nil || histB.Delay != 888 {
			t.Fatalf("expected node-b history untouched (888), got %+v", histB)
		}
		if nodeA.dials.Load() != 1 || nodeB.dials.Load() != 0 {
			t.Fatalf("dials: node-a=%d node-b=%d, want 1 and 0", nodeA.dials.Load(), nodeB.dials.Load())
		}
	})
}
