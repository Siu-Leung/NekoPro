// Package clashapi tests normal user-selected URLs on flat and nested groups.
package clashapi

import (
	"bufio"
	"context"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/urltest"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/group"
	metadata "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

const (
	defaultProbe  = "http://default-probe.example/health"
	nestedProbe   = "http://nested-probe.example/health"
	explicitProbe = "http://manual-probe.example/health"
)

// registerReviewGroup starts only the synchronous initialization stage to avoid periodic probes.
func registerReviewGroup(t *testing.T, ctx context.Context, manager *fakeDelayOutboundManager, name, probe, child string) adapter.Outbound {
	t.Helper()
	candidate, err := group.NewURLTest(ctx, nil, log.NewNOPFactory().Logger(), name, option.URLTestOutboundOptions{Outbounds: []string{child}, URL: probe})
	if err != nil {
		t.Fatal(err)
	}
	if err := candidate.(*group.URLTest).Start(adapter.StartStateStart, nil); err != nil {
		t.Fatal(err)
	}
	manager.byTag[name] = candidate
	manager.list = append(manager.list, candidate)
	return candidate
}

// TestExplicitDelayURLReachesNestedGroup checks the host reached by the real HTTP handler through memory streams.
func TestExplicitDelayURLReachesNestedGroup(t *testing.T) {
	for _, check := range []struct {
		scenario, query, expected string
		isNested                  bool
	}{
		{"flat-default", "", "default-probe.example", false},
		{"flat-explicit", explicitProbe, "manual-probe.example", false},
		{"nested-explicit", explicitProbe, "manual-probe.example", true},
	} {
		t.Run(check.scenario, func(t *testing.T) {
			ctx := service.ContextWithDefaultRegistry(context.Background())
			history := urltest.NewHistoryStorage()
			service.MustRegisterPtr(ctx, history)
			observed := make(chan string, 4)
			leaf := newTestDialerOutbound("mock-node", func(_ context.Context, _ string, address metadata.Socksaddr) (net.Conn, error) {
				caller, responder := net.Pipe()
				observed <- address.AddrString()
				go func() {
					defer responder.Close()
					if request, err := http.ReadRequest(bufio.NewReader(responder)); err == nil {
						request.Body.Close()
						_, _ = fmt.Fprint(responder, "HTTP/1.1 204 No Content\r\nContent-Length: 0\r\n\r\n")
					}
				}()
				return caller, nil
			})
			manager := newFakeDelayOutboundManager(leaf, leaf)
			service.MustRegister[adapter.OutboundManager](ctx, manager)
			child := leaf.Tag()
			if check.isNested {
				child = registerReviewGroup(t, ctx, manager, "inner", nestedProbe, child).Tag()
			}
			root := registerReviewGroup(t, ctx, manager, "root", defaultProbe, child)
			server := &Server{ctx: ctx, outbound: manager, urlTestHistory: history, logger: log.NewNOPFactory().Logger()}
			recorder := httptest.NewRecorder()
			request := httptest.NewRequest(http.MethodGet, "/root/delay?timeout=2000&url="+url.QueryEscape(check.query), nil)
			groupRouter(server).ServeHTTP(recorder, request)
			if recorder.Code != http.StatusOK {
				t.Fatalf("code=%d body=%s", recorder.Code, recorder.Body.String())
			}
			if len(observed) != 1 {
				t.Fatalf("probes=%d root=%s body=%s", len(observed), root.Tag(), recorder.Body.String())
			}
			actual := <-observed
			t.Logf("destination=%s expected=%s API body=%s", actual, check.expected, recorder.Body.String())
			if actual != check.expected {
				t.Error("explicit URL did not reach the nested member")
			}
		})
	}
}
