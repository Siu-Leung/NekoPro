package v2raywebsocket

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"

	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/json/badoption"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/ws"
)

func TestClientPreservesPathQueryParametersInHandshakeRequest(t *testing.T) {
	tests := []struct {
		name           string
		optionPath     string
		wantPath       string
		wantRawQuery   string
		wantRequestURI string
	}{
		{
			name:           "plain path without query",
			optionPath:     "/ws",
			wantPath:       "/ws",
			wantRawQuery:   "",
			wantRequestURI: "/ws",
		},
		{
			name:           "path with query parameters",
			optionPath:     "/ws?token=secret123&mode=fast",
			wantPath:       "/ws",
			wantRawQuery:   "token=secret123&mode=fast",
			wantRequestURI: "/ws?token=secret123&mode=fast",
		},
		{
			name:           "relative path with query parameters",
			optionPath:     "chat?room=42",
			wantPath:       "/chat",
			wantRawQuery:   "room=42",
			wantRequestURI: "/chat?room=42",
		},
		{
			name:           "query only path",
			optionPath:     "?v=2",
			wantPath:       "/",
			wantRawQuery:   "v=2",
			wantRequestURI: "/?v=2",
		},
	}

	for _, tc := range tests {
		t.Run(tc.name, func(t *testing.T) {
			observedCh := make(chan *url.URL, 1)
			rawURICh := make(chan string, 1)
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				uCopy := *r.URL
				observedCh <- &uCopy
				rawURICh <- r.RequestURI
				conn, _, _, err := ws.UpgradeHTTP(r, w)
				if err == nil {
					_ = conn.Close()
				}
			}))
			defer server.Close()

			serverAddr := M.ParseSocksaddr(server.Listener.Addr().String())
			clientIface, err := NewClient(
				context.Background(),
				N.SystemDialer,
				serverAddr,
				option.V2RayWebsocketOptions{Path: tc.optionPath},
				nil,
			)
			if err != nil {
				t.Fatalf("NewClient(%q) failed: %v", tc.optionPath, err)
			}

			conn, err := clientIface.DialContext(context.Background())
			if err != nil {
				t.Fatalf("DialContext(%q) failed: %v", tc.optionPath, err)
			}
			_ = conn.Close()

			observedURL := <-observedCh
			observedRawURI := <-rawURICh
			if strings.Contains(observedRawURI, "%3F") || strings.Contains(observedRawURI, "%3f") {
				t.Fatalf("query separator was percent-encoded in RequestURI: %q", observedRawURI)
			}
			if observedURL.Path != tc.wantPath {
				t.Fatalf("URL.Path = %q, want %q (rawURI=%q)", observedURL.Path, tc.wantPath, observedRawURI)
			}
			if observedURL.RawQuery != tc.wantRawQuery {
				t.Fatalf("URL.RawQuery = %q, want %q (rawURI=%q)", observedURL.RawQuery, tc.wantRawQuery, observedRawURI)
			}
			if observedRawURI != tc.wantRequestURI {
				t.Fatalf("RequestURI = %q, want %q", observedRawURI, tc.wantRequestURI)
			}
		})
	}
}

func TestClientPreservesQueryParametersWithEarlyDataPath(t *testing.T) {
	rawURICh := make(chan string, 1)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		rawURICh <- r.RequestURI
		conn, _, _, err := ws.UpgradeHTTP(r, w)
		if err == nil {
			_ = conn.Close()
		}
	}))
	defer server.Close()

	serverAddr := M.ParseSocksaddr(server.Listener.Addr().String())
	clientIface, err := NewClient(
		context.Background(),
		N.SystemDialer,
		serverAddr,
		option.V2RayWebsocketOptions{
			Path:         "/ws?token=abc",
			MaxEarlyData: 64,
		},
		nil,
	)
	if err != nil {
		t.Fatalf("NewClient failed: %v", err)
	}
	conn, err := clientIface.DialContext(context.Background())
	if err != nil {
		t.Fatalf("DialContext failed: %v", err)
	}
	defer conn.Close()

	if _, err := conn.Write([]byte("hi")); err != nil {
		// Peer closes right after upgrade, ignore closed write error if server saw handshake
		if _, ok := err.(net.Error); !ok && !strings.Contains(err.Error(), "EOF") && !strings.Contains(err.Error(), "closed") {
			t.Fatalf("early data Write failed: %v", err)
		}
	}

	rawURI := <-rawURICh
	if !strings.HasSuffix(rawURI, "?token=abc") || strings.Contains(rawURI, "%3F") {
		t.Fatalf("expected early-data RequestURI to preserve ?token=abc query string, got %q", rawURI)
	}
}

func TestClientHostHeaderAndUserAgentForCDN(t *testing.T) {
	// Verify default Host omits :443 on TLS / :80 on plain WS, honors explicit Host,
	// forwards custom headers, and does not send Go-http-client/1.1 by default.
	var capturedHost, capturedUA, capturedReferer string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		capturedHost = r.Host
		capturedUA = r.Header.Get("User-Agent")
		capturedReferer = r.Header.Get("Referer")
		conn, _, _, err := ws.UpgradeHTTP(r, w)
		if err == nil {
			_ = conn.Close()
		}
	}))
	defer server.Close()

	serverAddr := M.ParseSocksaddr(server.Listener.Addr().String())
	clientIface, err := NewClient(
		context.Background(),
		N.SystemDialer,
		serverAddr,
		option.V2RayWebsocketOptions{
			Path: "/ws",
			Headers: badoption.HTTPHeader{
				"Host":    {"cdn.example.com"},
				"Referer": {"https://cdn.example.com/"},
			},
		},
		nil,
	)
	if err != nil {
		t.Fatalf("NewClient failed: %v", err)
	}
	conn, err := clientIface.DialContext(context.Background())
	if err != nil {
		t.Fatalf("DialContext failed: %v", err)
	}
	_ = conn.Close()

	if capturedHost != "cdn.example.com" {
		t.Fatalf("Host = %q, want %q", capturedHost, "cdn.example.com")
	}
	if capturedReferer != "https://cdn.example.com/" {
		t.Fatalf("Referer = %q, want %q", capturedReferer, "https://cdn.example.com/")
	}
	if strings.Contains(capturedUA, "Go-http-client") || capturedUA == "" {
		t.Fatalf("unexpected default User-Agent: %q", capturedUA)
	}

	// Verify default port 80 is stripped when no Host header is set.
	plainDefaultClient, err := NewClient(
		context.Background(),
		N.SystemDialer,
		M.ParseSocksaddrHostPort("cos-cdn-u.alicdn.win", 80),
		option.V2RayWebsocketOptions{Path: "/ws"},
		nil,
	)
	if err != nil {
		t.Fatalf("NewClient default port 80 failed: %v", err)
	}
	if got := plainDefaultClient.(*Client).requestURL.Host; got != "cos-cdn-u.alicdn.win" {
		t.Fatalf("plain port 80 requestURL.Host = %q, want %q", got, "cos-cdn-u.alicdn.win")
	}
}
