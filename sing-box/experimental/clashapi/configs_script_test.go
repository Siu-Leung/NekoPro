package clashapi

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/experimental/clashmode"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing/service"

	mDNS "github.com/miekg/dns"
)

type noopClearCacheDNSRouter struct {
	adapter.DNSRouter
}

func (n *noopClearCacheDNSRouter) ClearCache() {}

func (n *noopClearCacheDNSRouter) Exchange(ctx context.Context, message *mDNS.Msg, options adapter.DNSQueryOptions) (*mDNS.Msg, error) {
	return nil, nil
}

func newTestConfigServer(t *testing.T) (*Server, http.Handler) {
	t.Helper()
	ctx := service.ContextWith[adapter.DNSRouter](context.Background(), &noopClearCacheDNSRouter{})
	logFactory := log.NewNOPFactory()
	modeManager := clashmode.NewManager(ctx, logFactory.Logger(), "Rule", []string{"Rule", "Global", "Direct"})
	srv := &Server{
		ctx:       ctx,
		clashMode: modeManager,
		logger:    logFactory.Logger(),
	}
	return srv, configRouter(srv, logFactory)
}

func TestPatchConfigsAllowsModeAndRejectsUnsupportedKeys(t *testing.T) {
	srv, handler := newTestConfigServer(t)

	t.Run("PATCH mode only updates mode and returns 204", func(t *testing.T) {
		rec := httptest.NewRecorder()
		req := httptest.NewRequest(http.MethodPatch, "/", strings.NewReader(`{"mode":"Global"}`))
		handler.ServeHTTP(rec, req)
		if rec.Code != http.StatusNoContent {
			t.Fatalf("status = %d, want 204, body=%s", rec.Code, rec.Body.String())
		}
		if got := srv.clashMode.Mode(); got != "Global" {
			t.Fatalf("mode = %q, want Global", got)
		}
	})

	unsupportedPayloads := []string{
		`{"port":7890}`,
		`{"socks-port":7891}`,
		`{"redir-port":7892}`,
		`{"tproxy-port":7893}`,
		`{"mixed-port":7890}`,
		`{"allow-lan":true}`,
		`{"bind-address":"0.0.0.0"}`,
		`{"log-level":"debug"}`,
		`{"ipv6":true}`,
		`{"tun":{"enable":true}}`,
		`{"unknown-key":"value"}`,
		`{"mode":"Direct","allow-lan":true}`,
	}
	for _, body := range unsupportedPayloads {
		t.Run("rejects "+body, func(t *testing.T) {
			rec := httptest.NewRecorder()
			req := httptest.NewRequest(http.MethodPatch, "/", strings.NewReader(body))
			handler.ServeHTTP(rec, req)
			if rec.Code != http.StatusBadRequest {
				t.Fatalf("PATCH %s status = %d, want 400, body=%s", body, rec.Code, rec.Body.String())
			}
			var errResp HTTPError
			if err := json.Unmarshal(rec.Body.Bytes(), &errResp); err != nil {
				t.Fatalf("unmarshal error response for %s: %v", body, err)
			}
			if errResp.Message != "only mode can be updated at runtime" {
				t.Fatalf("message = %q, want %q", errResp.Message, "only mode can be updated at runtime")
			}
		})
	}
	// Mixed payload {"mode":"Direct","allow-lan":true} must NOT have mutated mode.
	if got := srv.clashMode.Mode(); got != "Global" {
		t.Fatalf("mode mutated by rejected mixed PATCH: got %q, want Global", got)
	}

	for _, invalidMode := range []string{"bogus", ""} {
		t.Run("rejects unsupported mode "+invalidMode, func(t *testing.T) {
			rec := httptest.NewRecorder()
			req := httptest.NewRequest(http.MethodPatch, "/", strings.NewReader(`{"mode":"`+invalidMode+`"}`))
			handler.ServeHTTP(rec, req)
			if rec.Code != http.StatusBadRequest || srv.clashMode.Mode() != "Global" {
				t.Fatalf("status=%d mode=%q, want 400 and unchanged Global", rec.Code, srv.clashMode.Mode())
			}
		})
	}

	malformedPayloads := []string{
		`null`,
		`[]`,
		`"string"`,
		`{invalid`,
		`{"mode":123}`,
	}
	for _, body := range malformedPayloads {
		t.Run("malformed "+body, func(t *testing.T) {
			rec := httptest.NewRecorder()
			req := httptest.NewRequest(http.MethodPatch, "/", strings.NewReader(body))
			handler.ServeHTTP(rec, req)
			if rec.Code != http.StatusBadRequest {
				t.Fatalf("PATCH %s status = %d, want 400, body=%s", body, rec.Code, rec.Body.String())
			}
		})
	}
}

func TestPutConfigsAndPatchScriptReturnNotImplemented(t *testing.T) {
	_, cfgHandler := newTestConfigServer(t)

	rec := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodPut, "/", strings.NewReader(`{"path":"/tmp/config.yaml"}`))
	cfgHandler.ServeHTTP(rec, req)
	if rec.Code != http.StatusNotImplemented {
		t.Fatalf("PUT /configs status = %d, want 501, body=%s", rec.Code, rec.Body.String())
	}
	var errResp HTTPError
	if err := json.Unmarshal(rec.Body.Bytes(), &errResp); err != nil {
		t.Fatalf("unmarshal PUT /configs error: %v", err)
	}
	if errResp.Message == "" {
		t.Fatal("expected non-empty error message from PUT /configs")
	}

	sHandler := scriptRouter()
	rec2 := httptest.NewRecorder()
	req2 := httptest.NewRequest(http.MethodPatch, "/", strings.NewReader(`{"script":"def main(ctx, meta): return 'DIRECT'"}`))
	sHandler.ServeHTTP(rec2, req2)
	if rec2.Code != http.StatusNotImplemented {
		t.Fatalf("PATCH /script status = %d, want 501, body=%s", rec2.Code, rec2.Body.String())
	}
	var errResp2 HTTPError
	if err := json.Unmarshal(rec2.Body.Bytes(), &errResp2); err != nil {
		t.Fatalf("unmarshal PATCH /script error: %v", err)
	}
	if errResp2.Message == "" {
		t.Fatal("expected non-empty error message from PATCH /script")
	}
}
