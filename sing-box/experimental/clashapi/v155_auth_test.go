package clashapi

import (
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestSameOriginCookieContextRejectsCrossSiteAndNoneGET(t *testing.T) {
	reqNone := httptest.NewRequest(http.MethodGet, "http://127.0.0.1:9090/configs", nil)
	reqNone.Header.Set("Sec-Fetch-Site", "none")
	if hasValidSameOriginCookieContext(reqNone, "9090") {
		t.Fatalf("expected GET with Sec-Fetch-Site: none to be rejected for cookie auth")
	}

	reqCross := httptest.NewRequest(http.MethodGet, "http://127.0.0.1:9090/configs", nil)
	reqCross.Header.Set("Sec-Fetch-Site", "cross-site")
	if hasValidSameOriginCookieContext(reqCross, "9090") {
		t.Fatalf("expected GET with Sec-Fetch-Site: cross-site to be rejected for cookie auth")
	}

	reqNoHeaders := httptest.NewRequest(http.MethodGet, "http://127.0.0.1:9090/configs", nil)
	if hasValidSameOriginCookieContext(reqNoHeaders, "9090") {
		t.Fatalf("expected GET without Sec-Fetch-Site/Origin/Referer to be rejected for cookie auth")
	}

	reqSame := httptest.NewRequest(http.MethodGet, "http://127.0.0.1:9090/configs", nil)
	reqSame.Header.Set("Sec-Fetch-Site", "same-origin")
	if !hasValidSameOriginCookieContext(reqSame, "9090") {
		t.Fatalf("expected GET with Sec-Fetch-Site: same-origin to be accepted")
	}
}

func TestLoopbackOriginSupportsIPv6AndDynamicPort(t *testing.T) {
	if !isAllowedLoopbackOrigin("http://[::1]:19090", "19090", false) {
		t.Fatalf("expected IPv6 loopback with dynamic port to be allowed")
	}
	if isAllowedLoopbackOrigin("http://127.0.0.1:9090", "19090", false) {
		t.Fatalf("expected mismatched port to be rejected when dynamic port is 19090")
	}
	if !isAllowedLoopbackOrigin("http://127.0.0.1:19090", "19090", false) {
		t.Fatalf("expected IPv4 loopback with dynamic port to be allowed")
	}
}
