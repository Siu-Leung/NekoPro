package clashapi

import (
	"bytes"
	"context"
	"crypto/subtle"
	"errors"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/sagernet/cors"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/trafficcontrol"
	"github.com/sagernet/sing-box/common/urltest"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/experimental"
	"github.com/sagernet/sing-box/experimental/clashmode"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/json"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/filemanager"
	"github.com/sagernet/ws"
	"github.com/sagernet/ws/wsutil"

	"github.com/go-chi/chi/v5"
	"github.com/go-chi/render"
)

func init() {
	experimental.RegisterClashServerConstructor(NewServer)
}

var _ adapter.LifecycleService = (*Server)(nil)

type Server struct {
	ctx            context.Context
	network        adapter.NetworkManager
	router         adapter.Router
	dnsRouter      adapter.DNSRouter
	outbound       adapter.OutboundManager
	endpoint       adapter.EndpointManager
	logger         log.Logger
	httpServer     *http.Server
	trafficManager *trafficcontrol.Manager
	urlTestHistory *urltest.HistoryStorage
	clashMode      *clashmode.Manager
	logDebug       bool

	externalController       bool
	externalUI               string
	externalUIDownloadURL    string
	externalUIDownloadDetour string
	externalUITestHTTPClient *http.Client
	externalUIMu             sync.Mutex
	controllerPort           atomic.Pointer[string]
}

func NewServer(ctx context.Context, logFactory log.ObservableFactory, options option.ClashAPIOptions) (adapter.LifecycleService, error) {
	trafficManager := service.PtrFromContext[trafficcontrol.Manager](ctx)
	if trafficManager == nil {
		return nil, E.New("missing traffic manager")
	}
	urlTestHistory := service.PtrFromContext[urltest.HistoryStorage](ctx)
	if urlTestHistory == nil {
		return nil, E.New("missing URL test history storage")
	}
	clashMode := service.PtrFromContext[clashmode.Manager](ctx)
	if clashMode == nil {
		return nil, E.New("missing clash mode manager")
	}
	chiRouter := chi.NewRouter()
	s := &Server{
		ctx:       ctx,
		network:   service.FromContext[adapter.NetworkManager](ctx),
		router:    service.FromContext[adapter.Router](ctx),
		dnsRouter: service.FromContext[adapter.DNSRouter](ctx),
		outbound:  service.FromContext[adapter.OutboundManager](ctx),
		endpoint:  service.FromContext[adapter.EndpointManager](ctx),
		logger:    logFactory.NewLogger("clash-api"),
		httpServer: &http.Server{
			Addr:              options.ExternalController,
			Handler:           chiRouter,
			ReadHeaderTimeout: 10 * time.Second,
		},
		trafficManager:           trafficManager,
		urlTestHistory:           urlTestHistory,
		clashMode:                clashMode,
		logDebug:                 logFactory.Level() >= log.LevelDebug,
		externalController:       options.ExternalController != "",
		externalUIDownloadURL:    options.ExternalUIDownloadURL,
		externalUIDownloadDetour: options.ExternalUIDownloadDetour,
	}
	initialPort := extractControllerPort(options.ExternalController)
	s.controllerPort.Store(&initialPort)
	//goland:noinspection GoDeprecation
	//nolint:staticcheck
	if options.StoreMode || options.StoreSelected || options.StoreFakeIP || options.CacheFile != "" || options.CacheID != "" {
		return nil, E.New("cache_file and related fields in Clash API is deprecated in sing-box 1.8.0, use experimental.cache_file instead.")
	}
	controllerPortProvider := func() string {
		if p := s.controllerPort.Load(); p != nil && *p != "" {
			return *p
		}
		return defaultClashControllerPort
	}
	corsOptions := cors.Options{
		AllowedMethods:      []string{"GET", "HEAD", "POST", "PUT", "PATCH", "DELETE"},
		AllowedHeaders:      []string{"Content-Type", "Authorization"},
		AllowPrivateNetwork: options.AccessControlAllowPrivateNetwork,
		MaxAge:              300,
	}
	if len(options.AccessControlAllowOrigin) > 0 {
		corsOptions.AllowedOrigins = options.AccessControlAllowOrigin
	} else if options.Secret == "" {
		corsOptions.AllowOriginFunc = func(r *http.Request, origin string) bool {
			return isAllowedLoopbackOrigin(origin, controllerPortProvider(), false)
		}
	} else {
		corsOptions.AllowedOrigins = []string{"*"}
	}
	corsMiddleware := cors.New(corsOptions)
	chiRouter.Use(corsMiddleware.Handler)
	chiRouter.Group(func(r chi.Router) {
		r.Use(authenticationWithPortProvider(options.Secret, controllerPortProvider))
		r.Get("/", hello(options.ExternalUI != ""))
		r.Get("/logs", getLogs(s.ctx, logFactory))
		r.Get("/traffic", traffic(s.ctx, trafficManager))
		r.Get("/version", version)
		r.Mount("/configs", configRouter(s, logFactory))
		r.Mount("/proxies", proxyRouter(s, s.router))
		r.Mount("/rules", ruleRouter(s.router))
		r.Mount("/connections", connectionRouter(s.ctx, s.network, trafficManager))
		r.Mount("/providers/proxies", proxyProviderRouter())
		r.Mount("/providers/rules", ruleProviderRouter())
		r.Mount("/script", scriptRouter())
		r.Mount("/profile", profileRouter())
		r.Mount("/cache", cacheRouter(ctx))
		r.Mount("/dns", dnsRouter(s.dnsRouter))

		s.setupMetaAPI(r)
	})
	if options.ExternalUI != "" {
		s.externalUI = filemanager.BasePath(ctx, os.ExpandEnv(options.ExternalUI))
		_, err := filemanager.ReadDir(ctx, s.externalUI)
		if err != nil && !os.IsNotExist(err) {
			return nil, E.Cause(err, "read external UI directory")
		}
		mountBuiltInPanels(chiRouter, func() string { return s.externalUI })
	}
	return s, nil
}

func (s *Server) Name() string {
	return "clash server"
}

func (s *Server) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage != adapter.StartStateStarted {
		return nil
	}
	if s.externalController {
		s.checkAndDownloadExternalUI()
		var (
			listener net.Listener
			err      error
		)
		for range 3 {
			listener, err = net.Listen(M.NetworkFromNetAddr(N.NetworkTCP, M.ParseSocksaddr(s.httpServer.Addr).Addr), s.httpServer.Addr)
			if runtime.GOOS == "android" && errors.Is(err, syscall.EADDRINUSE) {
				time.Sleep(100 * time.Millisecond)
				continue
			}
			break
		}
		if err != nil {
			return E.Cause(err, "external controller listen error")
		}
		if _, boundPort, splitErr := net.SplitHostPort(listener.Addr().String()); splitErr == nil && boundPort != "" && boundPort != "0" {
			s.controllerPort.Store(&boundPort)
		}
		scope.Add(s.httpServer.Close)
		s.logger.Info("restful api listening at ", listener.Addr())
		go func() {
			err = s.httpServer.Serve(listener)
			if err != nil && !errors.Is(err, http.ErrServerClosed) {
				s.logger.Error("external controller serve error: ", err)
			}
		}()
	}
	return nil
}

// ClashAuthCookieName is the HttpOnly session cookie injected by Android WebView
// for same-origin loopback Clash API dashboard authentication without URL secrets.
const ClashAuthCookieName = "nekopro_clash_auth"

const defaultClashControllerPort = "9090"

func isWebSocketUpgrade(r *http.Request) bool {
	return r != nil && strings.EqualFold(r.Header.Get("Upgrade"), "websocket")
}

func secretsMatch(provided, expected string) bool {
	if expected == "" || provided == "" {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(provided), []byte(expected)) == 1
}

func extractControllerPort(controllerAddr string) string {
	trimmed := strings.TrimSpace(controllerAddr)
	if trimmed == "" {
		return defaultClashControllerPort
	}
	_, port, err := net.SplitHostPort(trimmed)
	if err != nil || port == "" || port == "0" {
		return defaultClashControllerPort
	}
	return port
}

func isAllowedLoopbackOrigin(rawURL string, expectedPort string, allowPath bool) bool {
	parsed, err := url.Parse(rawURL)
	if err != nil || parsed.User != nil {
		return false
	}
	if !strings.EqualFold(parsed.Scheme, "http") {
		return false
	}
	if !allowPath && (parsed.Path != "" || parsed.RawQuery != "" || parsed.Fragment != "") {
		return false
	}
	host := parsed.Hostname()
	if host != "127.0.0.1" && host != "::1" && !strings.EqualFold(host, "localhost") {
		return false
	}
	port := parsed.Port()
	if port == "" {
		port = "80"
	}
	return port == expectedPort
}

func hasValidSameOriginCookieContext(r *http.Request, controllerPort string) bool {
	secFetchSite := strings.TrimSpace(r.Header.Get("Sec-Fetch-Site"))
	if secFetchSite != "" && !strings.EqualFold(secFetchSite, "same-origin") {
		return false
	}

	origin := strings.TrimSpace(r.Header.Get("Origin"))
	referer := strings.TrimSpace(r.Header.Get("Referer"))
	requireOriginOrReferer := isWebSocketUpgrade(r) || (r.Method != http.MethodGet && r.Method != http.MethodHead)

	if origin != "" {
		return isAllowedLoopbackOrigin(origin, controllerPort, false)
	}
	if referer != "" {
		return isAllowedLoopbackOrigin(referer, controllerPort, true)
	}
	if requireOriginOrReferer {
		return false
	}
	// For GET/HEAD without Origin or Referer, require Sec-Fetch-Site: same-origin so
	// cross-site top-level navigations or no-referrer requests cannot trigger side-effecting GETs.
	return strings.EqualFold(secFetchSite, "same-origin")
}

func isLoopbackHostHeader(rawHost string) bool {
	trimmed := strings.TrimSpace(rawHost)
	if trimmed == "" {
		return false
	}
	host := trimmed
	if h, _, err := net.SplitHostPort(trimmed); err == nil {
		host = h
	} else if strings.HasPrefix(trimmed, "[") && strings.HasSuffix(trimmed, "]") {
		host = trimmed[1 : len(trimmed)-1]
	}
	return host == "127.0.0.1" || host == "::1" || strings.EqualFold(host, "localhost")
}

// hasValidNoSecretRequestContext guards Clash API deployments configured with an
// empty secret against browser CSWSH, cross-site requests, and DNS rebinding while
// preserving non-browser loopback CLI/test clients.
func hasValidNoSecretRequestContext(r *http.Request, controllerPort string) bool {
	if !isLoopbackHostHeader(r.Host) {
		return false
	}
	secFetchSite := strings.TrimSpace(r.Header.Get("Sec-Fetch-Site"))
	if secFetchSite != "" && !strings.EqualFold(secFetchSite, "same-origin") && !strings.EqualFold(secFetchSite, "none") {
		return false
	}
	if origin := strings.TrimSpace(r.Header.Get("Origin")); origin != "" {
		if !isAllowedLoopbackOrigin(origin, controllerPort, false) {
			return false
		}
	}
	if referer := strings.TrimSpace(r.Header.Get("Referer")); referer != "" {
		if !isAllowedLoopbackOrigin(referer, controllerPort, true) {
			return false
		}
	}
	return true
}

func authentication(serverSecret string) func(next http.Handler) http.Handler {
	return authenticationWithPort(serverSecret, defaultClashControllerPort)
}

func authenticationWithPort(serverSecret string, controllerPort string) func(next http.Handler) http.Handler {
	if controllerPort == "" {
		controllerPort = defaultClashControllerPort
	}
	return authenticationWithPortProvider(serverSecret, func() string { return controllerPort })
}

func authenticationWithPortProvider(serverSecret string, portProvider func() string) func(next http.Handler) http.Handler {
	return func(next http.Handler) http.Handler {
		fn := func(w http.ResponseWriter, r *http.Request) {
			controllerPort := defaultClashControllerPort
			if portProvider != nil {
				if p := portProvider(); p != "" {
					controllerPort = p
				}
			}
			if serverSecret == "" {
				if !hasValidNoSecretRequestContext(r, controllerPort) {
					render.Status(r, http.StatusForbidden)
					render.JSON(w, r, ErrUnauthorized)
					return
				}
				next.ServeHTTP(w, r)
				return
			}

			if header := r.Header.Get("Authorization"); header != "" {
				bearer, token, found := strings.Cut(header, " ")
				if found && bearer == "Bearer" && secretsMatch(token, serverSecret) {
					next.ServeHTTP(w, r)
					return
				}
			}

			// Browser WebSocket API does not support custom Authorization headers;
			// restrict ?token= strictly to GET WebSocket upgrades so REST mutations cannot spoof Upgrade.
			if r.Method == http.MethodGet && isWebSocketUpgrade(r) {
				if queryToken := r.URL.Query().Get("token"); queryToken != "" && secretsMatch(queryToken, serverSecret) {
					next.ServeHTTP(w, r)
					return
				}
			}

			if cookie, err := r.Cookie(ClashAuthCookieName); err == nil && secretsMatch(cookie.Value, serverSecret) {
				if hasValidSameOriginCookieContext(r, controllerPort) {
					next.ServeHTTP(w, r)
					return
				}
			}

			render.Status(r, http.StatusUnauthorized)
			render.JSON(w, r, ErrUnauthorized)
		}
		return http.HandlerFunc(fn)
	}
}

const (
	maxWebSocketClientFrameBytes int64 = 4096
	webSocketWriteTimeout              = 10 * time.Second
)

type wsConnWriter struct {
	conn net.Conn
	mu   sync.Mutex
}

func newWSConnWriter(conn net.Conn) *wsConnWriter {
	return &wsConnWriter{conn: conn}
}

func (w *wsConnWriter) WriteServerText(data []byte) error {
	w.mu.Lock()
	defer w.mu.Unlock()
	_ = w.conn.SetWriteDeadline(time.Now().Add(webSocketWriteTimeout))
	return wsutil.WriteServerText(w.conn, data)
}

func (w *wsConnWriter) writeRaw(data []byte) error {
	w.mu.Lock()
	defer w.mu.Unlock()
	_ = w.conn.SetWriteDeadline(time.Now().Add(webSocketWriteTimeout))
	_, err := w.conn.Write(data)
	return err
}

func (w *wsConnWriter) controlFrameHandler() wsutil.FrameHandlerFunc {
	var frameBuf bytes.Buffer
	inner := wsutil.ControlFrameHandler(&frameBuf, ws.StateServerSide)
	return func(hdr ws.Header, r io.Reader) error {
		frameBuf.Reset()
		err := inner(hdr, r)
		if frameBuf.Len() > 0 {
			if writeErr := w.writeRaw(frameBuf.Bytes()); writeErr != nil && err == nil {
				return writeErr
			}
		}
		return err
	}
}

func writeWebSocketServerText(writer *wsConnWriter, data []byte) error {
	return writer.WriteServerText(data)
}

// monitorWebSocketClient reads and discards incoming client WebSocket frames until
// EOF or error, then closes conn and signals clientDone so write-only/idle server
// streams exit immediately when a WebView tab reloads or closes.
func monitorWebSocketClient(writer *wsConnWriter) <-chan struct{} {
	clientDone := make(chan struct{})
	go func() {
		defer close(clientDone)
		defer writer.conn.Close()
		controlHandler := writer.controlFrameHandler()
		reader := &wsutil.Reader{
			Source:         writer.conn,
			State:          ws.StateServerSide,
			MaxFrameSize:   maxWebSocketClientFrameBytes,
			OnIntermediate: controlHandler,
		}
		for {
			hdr, err := reader.NextFrame()
			if err != nil {
				return
			}
			if hdr.OpCode.IsControl() {
				if err = controlHandler(hdr, reader); err != nil {
					return
				}
				continue
			}
			if hdr.Length > maxWebSocketClientFrameBytes {
				return
			}
			if err = reader.Discard(); err != nil {
				return
			}
		}
	}()
	return clientDone
}

func hello(redirect bool) func(w http.ResponseWriter, r *http.Request) {
	return func(w http.ResponseWriter, r *http.Request) {
		contentType := r.Header.Get("Content-Type")
		if !redirect || contentType == "application/json" {
			render.JSON(w, r, render.M{"hello": "clash"})
		} else {
			http.Redirect(w, r, "/ui/", http.StatusTemporaryRedirect)
		}
	}
}

type Traffic struct {
	Up   int64 `json:"up"`
	Down int64 `json:"down"`
}

func traffic(ctx context.Context, trafficManager *trafficcontrol.Manager) func(w http.ResponseWriter, r *http.Request) {
	return func(w http.ResponseWriter, r *http.Request) {
		var (
			wsWriter   *wsConnWriter
			clientDone <-chan struct{}
		)
		if isWebSocketUpgrade(r) {
			conn, _, _, err := ws.UpgradeHTTP(r, w)
			if err != nil {
				return
			}
			defer conn.Close()
			wsWriter = newWSConnWriter(conn)
			clientDone = monitorWebSocketClient(wsWriter)
		}

		if wsWriter == nil {
			w.Header().Set("Content-Type", "application/json")
			render.Status(r, http.StatusOK)
		}

		tick := time.NewTicker(time.Second)
		defer tick.Stop()
		buf := &bytes.Buffer{}
		uploadTotal, downloadTotal := trafficManager.Total()
		for {
			select {
			case <-ctx.Done():
				return
			case <-r.Context().Done():
				return
			case <-clientDone:
				return
			case <-tick.C:
			}
			buf.Reset()
			uploadTotalNew, downloadTotalNew := trafficManager.Total()
			err := json.NewEncoder(buf).Encode(Traffic{
				Up:   uploadTotalNew - uploadTotal,
				Down: downloadTotalNew - downloadTotal,
			})
			if err != nil {
				break
			}
			if wsWriter == nil {
				_, err = w.Write(buf.Bytes())
				if flusher, ok := w.(http.Flusher); ok {
					flusher.Flush()
				}
			} else {
				err = writeWebSocketServerText(wsWriter, buf.Bytes())
			}
			if err != nil {
				break
			}

			uploadTotal = uploadTotalNew
			downloadTotal = downloadTotalNew
		}
	}
}

type Log struct {
	Type    string `json:"type"`
	Payload string `json:"payload"`
}

func getLogs(ctx context.Context, logFactory log.ObservableFactory) func(w http.ResponseWriter, r *http.Request) {
	return func(w http.ResponseWriter, r *http.Request) {
		levelText := r.URL.Query().Get("level")
		if levelText == "" {
			levelText = "info"
		}

		level, ok := log.ParseLevel(levelText)
		if ok != nil {
			render.Status(r, http.StatusBadRequest)
			render.JSON(w, r, ErrBadRequest)
			return
		}

		subscription, done, err := logFactory.Subscribe()
		if err != nil {
			render.Status(r, http.StatusNoContent)
			return
		}
		defer logFactory.UnSubscribe(subscription)

		var (
			wsWriter   *wsConnWriter
			clientDone <-chan struct{}
		)
		if isWebSocketUpgrade(r) {
			conn, _, _, upgradeErr := ws.UpgradeHTTP(r, w)
			if upgradeErr != nil {
				return
			}
			defer conn.Close()
			wsWriter = newWSConnWriter(conn)
			clientDone = monitorWebSocketClient(wsWriter)
		}

		if wsWriter == nil {
			w.Header().Set("Content-Type", "application/json")
			render.Status(r, http.StatusOK)
		}

		buf := &bytes.Buffer{}
		var logEntry log.Entry
		for {
			select {
			case <-ctx.Done():
				return
			case <-r.Context().Done():
				return
			case <-clientDone:
				return
			case <-done:
				return
			case logEntry = <-subscription:
			}
			if logEntry.Level > level {
				continue
			}
			buf.Reset()
			err = json.NewEncoder(buf).Encode(Log{
				Type:    log.FormatLevel(logEntry.Level),
				Payload: logEntry.Message,
			})
			if err != nil {
				break
			}
			if wsWriter == nil {
				_, err = w.Write(buf.Bytes())
				if flusher, ok := w.(http.Flusher); ok {
					flusher.Flush()
				}
			} else {
				err = writeWebSocketServerText(wsWriter, buf.Bytes())
			}

			if err != nil {
				break
			}
		}
	}
}

func version(w http.ResponseWriter, r *http.Request) {
	render.JSON(w, r, render.M{"version": "sing-box " + C.Version, "premium": true, "meta": true})
}
