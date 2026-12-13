package api

import (
	"github.com/sagernet/sing-box/option"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestWebBridgeConfiguredOrigin(t *testing.T) {
	var options option.APIServiceOptions
	options.AccessControlAllowOrigin = append(options.AccessControlAllowOrigin, "https://app.example")
	handler := newHTTPHandler(nil, nil, options, nil)
	request := httptest.NewRequest(http.MethodGet, "/", nil)
	request.Header.Set("Origin", "https://other.example")
	request.Header.Set("Upgrade", "websocket")
	request.Header.Set("Sec-WebSocket-Protocol", webSocketSubprotocol)
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	if response.Code != http.StatusForbidden {
		t.Fatal(response.Code)
	}
}
