package vless_xhttp

import (
	"context"
	"crypto/x509"
	"encoding/hex"
	stdjson "encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/metacubex/mihomo/adapter/outbound"
	"github.com/metacubex/mihomo/component/resolver"
	tlsC "github.com/metacubex/mihomo/component/tls"
	C "github.com/metacubex/mihomo/constant"

	"github.com/sagernet/sing-box/adapter"
	outboundAdapter "github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/releaseconn"
	boxConstant "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/mihomo_adapter"
	"github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/common/uot"
)

func RegisterOutbound(registry *outboundAdapter.Registry) {
	outboundAdapter.Register[option.VlessXHTTPOutboundOptions](registry, boxConstant.TypeVlessXHTTP, NewOutbound)
}

type Outbound struct {
	outboundAdapter.Adapter
	ctx       context.Context
	pool      *mihomo_adapter.ProxyPool
	logger    log.ContextLogger
	uotClient *uot.Client
}

func isRecognizedBrowserFingerprint(fp string) bool {
	if strings.EqualFold(fp, "none") {
		return true
	}
	_, ok := tlsC.GetFingerprint(fp)
	return ok
}

func parseFingerprintStrict(fp, clientFP string) (certFingerprint string, browserFingerprint string, err error) {
	browserFingerprint = strings.TrimSpace(clientFP)
	if browserFingerprint != "" && !isRecognizedBrowserFingerprint(browserFingerprint) {
		return "", "", fmt.Errorf("vless_xhttp: unrecognized client_fingerprint %q", browserFingerprint)
	}
	fp = strings.TrimSpace(fp)
	if fp == "" {
		return "", browserFingerprint, nil
	}
	if strings.Contains(fp, ",") {
		for _, pin := range strings.Split(fp, ",") {
			raw, err := hex.DecodeString(strings.ReplaceAll(strings.TrimSpace(pin), ":", ""))
			if err != nil || len(raw) != 32 {
				return "", "", fmt.Errorf("vless_xhttp: invalid certificate SHA-256 fingerprint list")
			}
		}
		return fp, browserFingerprint, nil
	}
	clean := strings.ReplaceAll(fp, ":", "")
	if len(clean) == 64 {
		if _, decErr := hex.DecodeString(clean); decErr == nil {
			return fp, browserFingerprint, nil
		}
	}
	if browserFingerprint != "" {
		return "", "", fmt.Errorf("vless_xhttp: invalid TLS certificate SHA-256 fingerprint %q (expected 64 hex chars)", fp)
	}
	if !isRecognizedBrowserFingerprint(fp) {
		return "", "", fmt.Errorf("vless_xhttp: unrecognized fingerprint %q (expected 64-hex SHA-256 cert pin or valid uTLS fingerprint)", fp)
	}
	return "", fp, nil
}

func parseFingerprint(fp, clientFP string) (certFingerprint string, browserFingerprint string) {
	certFingerprint, browserFingerprint, _ = parseFingerprintStrict(fp, clientFP)
	return
}

// resolveNetwork maps the configured transport to Mihomo's VLESS network.
// Only xhttp and raw tcp are configured by this bridge.
func resolveNetwork(network string) (string, error) {
	switch n := strings.ToLower(strings.TrimSpace(network)); n {
	case "", "xhttp", "splithttp":
		return "xhttp", nil
	case "tcp", "raw":
		return "tcp", nil
	default:
		return "", fmt.Errorf("vless_xhttp: unsupported network %q (supported: xhttp, tcp)", network)
	}
}

func applyXHTTPExtra(opts *outbound.XHTTPOptions, rawExtra string) error {
	return applyXHTTPExtraWithResolver(opts, rawExtra, nil)
}

func applyXHTTPExtraWithResolver(opts *outbound.XHTTPOptions, rawExtra string, outboundResolver resolver.Resolver) error {
	rawExtra = strings.TrimSpace(rawExtra)
	if rawExtra == "" {
		return nil
	}
	var extra map[string]any
	if err := stdjson.Unmarshal([]byte(rawExtra), &extra); err != nil {
		return fmt.Errorf("vless_xhttp: invalid xhttp_extra JSON: %w", err)
	}
	getStr := func(m map[string]any, keys ...string) string {
		for _, k := range keys {
			if v, ok := m[k]; ok && v != nil {
				switch val := v.(type) {
				case string:
					return val
				case float64:
					if val == float64(int64(val)) {
						return strconv.FormatInt(int64(val), 10)
					}
					return fmt.Sprintf("%v", val)
				case bool:
					return strconv.FormatBool(val)
				}
			}
		}
		return ""
	}
	getBool := func(m map[string]any, keys ...string) (bool, bool) {
		for _, k := range keys {
			if v, ok := m[k]; ok && v != nil {
				switch val := v.(type) {
				case bool:
					return val, true
				case string:
					if b, err := strconv.ParseBool(strings.TrimSpace(val)); err == nil {
						return b, true
					}
				}
			}
		}
		return false, false
	}
	getInt := func(m map[string]any, keys ...string) (int, bool) {
		for _, k := range keys {
			if v, ok := m[k]; ok && v != nil {
				switch val := v.(type) {
				case float64:
					return int(val), true
				case string:
					if n, err := strconv.Atoi(strings.TrimSpace(val)); err == nil {
						return n, true
					}
				}
			}
		}
		return 0, false
	}
	getMap := func(m map[string]any, keys ...string) (map[string]any, bool) {
		for _, k := range keys {
			if v, ok := m[k]; ok && v != nil {
				if sub, isMap := v.(map[string]any); isMap {
					return sub, true
				}
			}
		}
		return nil, false
	}

	if v := getStr(extra, "xPaddingBytes", "x-padding-bytes"); v != "" {
		opts.XPaddingBytes = v
	}
	if b, ok := getBool(extra, "xPaddingObfsMode", "x-padding-obfs-mode"); ok {
		opts.XPaddingObfsMode = b
	}
	if v := getStr(extra, "xPaddingKey", "x-padding-key"); v != "" {
		opts.XPaddingKey = v
	}
	if v := getStr(extra, "xPaddingHeader", "x-padding-header"); v != "" {
		opts.XPaddingHeader = v
	}
	if v := getStr(extra, "xPaddingPlacement", "x-padding-placement"); v != "" {
		opts.XPaddingPlacement = v
	}
	if v := getStr(extra, "xPaddingMethod", "x-padding-method"); v != "" {
		opts.XPaddingMethod = v
	}
	if v := getStr(extra, "uplinkHTTPMethod", "uplinkHttpMethod", "uplink-http-method"); v != "" {
		opts.UplinkHTTPMethod = v
	}
	if v := getStr(extra, "sessionPlacement", "session-placement"); v != "" {
		opts.SessionPlacement = v
	}
	if v := getStr(extra, "sessionKey", "session-key"); v != "" {
		opts.SessionKey = v
	}
	if v := getStr(extra, "sessionTable", "session-table"); v != "" {
		opts.SessionTable = v
	}
	if v := getStr(extra, "sessionLength", "session-length"); v != "" {
		opts.SessionLength = v
	}
	if v := getStr(extra, "seqPlacement", "seq-placement"); v != "" {
		opts.SeqPlacement = v
	}
	if v := getStr(extra, "seqKey", "seq-key"); v != "" {
		opts.SeqKey = v
	}
	if v := getStr(extra, "uplinkDataPlacement", "uplink-data-placement"); v != "" {
		opts.UplinkDataPlacement = v
	}
	if v := getStr(extra, "uplinkDataKey", "uplink-data-key"); v != "" {
		opts.UplinkDataKey = v
	}
	if v := getStr(extra, "uplinkChunkSize", "uplink-chunk-size"); v != "" {
		opts.UplinkChunkSize = v
	}
	if b, ok := getBool(extra, "noGRPCHeader", "noGrpcHeader", "no-grpc-header"); ok {
		opts.NoGRPCHeader = b
	}
	if v := getStr(extra, "scMaxEachPostBytes", "sc-max-each-post-bytes"); v != "" {
		opts.ScMaxEachPostBytes = v
	}
	if v := getStr(extra, "scMinPostsIntervalMs", "sc-min-posts-interval-ms"); v != "" {
		opts.ScMinPostsIntervalMs = v
	}
	if n, ok := getInt(extra, "maxReceiveBufferPerStream", "max-receive-buffer-per-stream"); ok && n > 0 {
		opts.MaxReceiveBufferPerStream = n
	}
	if hdrs, ok := extra["headers"].(map[string]any); ok && len(hdrs) > 0 {
		if opts.Headers == nil {
			opts.Headers = make(map[string]string, len(hdrs))
		}
		for k, v := range hdrs {
			opts.Headers[k] = fmt.Sprint(v)
		}
	}
	parseReuse := func(m map[string]any) *outbound.XHTTPReuseSettings {
		rs := &outbound.XHTTPReuseSettings{
			MaxConcurrency:   getStr(m, "maxConcurrency", "max-concurrency"),
			MaxConnections:   getStr(m, "maxConnections", "max-connections"),
			CMaxReuseTimes:   getStr(m, "cMaxReuseTimes", "c-max-reuse-times"),
			HMaxRequestTimes: getStr(m, "hMaxRequestTimes", "h-max-request-times"),
			HMaxReusableSecs: getStr(m, "hMaxReusableSecs", "h-max-reusable-secs"),
		}
		if kp, ok := getInt(m, "hKeepAlivePeriod", "h-keep-alive-period"); ok {
			rs.HKeepAlivePeriod = kp
		}
		return rs
	}
	if xmux, ok := getMap(extra, "xmux", "reuseSettings", "reuse-settings"); ok {
		opts.ReuseSettings = parseReuse(xmux)
	}
	if dlMap, ok := getMap(extra, "downloadSettings", "download-settings"); ok {
		dl := &outbound.XHTTPDownloadSettings{}
		if v := getStr(dlMap, "path"); v != "" {
			dl.Path = &v
		}
		if v := getStr(dlMap, "host"); v != "" {
			dl.Host = &v
		}
		if hdrs, hasHdrs := dlMap["headers"].(map[string]any); hasHdrs && len(hdrs) > 0 {
			m := make(map[string]string, len(hdrs))
			for k, v := range hdrs {
				m[k] = fmt.Sprint(v)
			}
			dl.Headers = &m
		}
		if rsMap, hasRs := getMap(dlMap, "xmux", "reuseSettings", "reuse-settings"); hasRs {
			dl.ReuseSettings = parseReuse(rsMap)
		}
		if n, hasBuf := getInt(dlMap, "maxReceiveBufferPerStream", "max-receive-buffer-per-stream"); hasBuf && n > 0 {
			dl.MaxReceiveBufferPerStream = &n
		}
		if v := strings.Trim(strings.TrimSpace(getStr(dlMap, "server", "address")), "[]"); v != "" {
			dl.Server = &v
		}
		if p, hasPort := getInt(dlMap, "port"); hasPort && p > 0 && p <= 65535 {
			dl.Port = &p
		}
		if tlsVal, hasTLS := getBool(dlMap, "tls"); hasTLS {
			dl.TLS = &tlsVal
		} else if sec := strings.ToLower(strings.TrimSpace(getStr(dlMap, "security"))); sec == "tls" || sec == "reality" {
			t := true
			dl.TLS = &t
		} else if sec == "none" {
			f := false
			dl.TLS = &f
		}
		if rawAlpn, exists := dlMap["alpn"]; exists && rawAlpn != nil {
			var alpnList []string
			switch av := rawAlpn.(type) {
			case []any:
				for _, item := range av {
					if s := strings.TrimSpace(fmt.Sprint(item)); s != "" {
						alpnList = append(alpnList, s)
					}
				}
			case string:
				for _, item := range strings.Split(av, ",") {
					if s := strings.TrimSpace(item); s != "" {
						alpnList = append(alpnList, s)
					}
				}
			}
			if len(alpnList) > 0 {
				dl.ALPN = &alpnList
			}
		}
		if sni := strings.TrimSpace(getStr(dlMap, "servername", "serverName", "sni")); sni != "" {
			dl.ServerName = &sni
		}
		if scv, hasScv := getBool(dlMap, "skipCertVerify", "skip-cert-verify", "allowInsecure"); hasScv {
			dl.SkipCertVerify = &scv
		}
		dlCertFP, dlBrowserFP, fpErr := parseFingerprintStrict(
			getStr(dlMap, "fingerprint"),
			getStr(dlMap, "clientFingerprint", "client-fingerprint"),
		)
		if fpErr != nil {
			return fpErr
		}
		if dlCertFP != "" {
			dl.Fingerprint = &dlCertFP
		}
		if dlBrowserFP != "" && !strings.EqualFold(dlBrowserFP, "none") {
			dl.ClientFingerprint = &dlBrowserFP
		}
		if realityMap, hasReality := getMap(dlMap, "realityOpts", "reality-opts", "realitySettings"); hasReality {
			pubKey := strings.TrimSpace(getStr(realityMap, "publicKey", "public-key"))
			shortID := strings.TrimSpace(getStr(realityMap, "shortId", "short-id"))
			if pubKey != "" {
				dl.RealityOpts = &outbound.RealityOptions{
					PublicKey: pubKey,
					ShortID:   shortID,
				}
				t := true
				dl.TLS = &t
				if dl.ClientFingerprint == nil {
					defFP := "chrome"
					dl.ClientFingerprint = &defFP
				}
			}
		}
		if dl.RealityOpts != nil {
			if dl.Fingerprint != nil && strings.TrimSpace(*dl.Fingerprint) != "" {
				return errors.New("vless_xhttp: downloadSettings TLS certificate fingerprint cannot be combined with REALITY")
			}
			if dl.SkipCertVerify != nil && *dl.SkipCertVerify {
				return errors.New("vless_xhttp: downloadSettings skipCertVerify cannot be combined with REALITY")
			}
		}
		if echMap, hasECH := getMap(dlMap, "echOpts", "ech-opts"); hasECH {
			enabled, hasEn := getBool(echMap, "enable", "enabled")
			if !hasEn {
				enabled = true
			}
			if enabled {
				dl.ECHOpts = &outbound.ECHOptions{
					Enable:   true,
					Config:   strings.TrimSpace(getStr(echMap, "config")),
					Resolver: outboundResolver,
				}
			}
		}
		opts.DownloadSettings = dl
	}
	return nil
}

func validateDownloadSettingsSecurity(main *outbound.VlessOption) error {
	if main == nil || main.XHTTPOpts.DownloadSettings == nil {
		return nil
	}
	dl := main.XHTTPOpts.DownloadSettings
	if main.TLS && dl.TLS != nil && !*dl.TLS {
		return errors.New("vless_xhttp: downloadSettings cannot disable TLS when main transport uses TLS or REALITY")
	}
	if !main.SkipCertVerify && dl.SkipCertVerify != nil && *dl.SkipCertVerify {
		return errors.New("vless_xhttp: downloadSettings cannot enable skipCertVerify when main transport verifies certificates")
	}
	if dl.RealityOpts != nil && strings.TrimSpace(dl.RealityOpts.PublicKey) != "" {
		if dl.Fingerprint != nil && strings.TrimSpace(*dl.Fingerprint) != "" {
			return errors.New("vless_xhttp: downloadSettings TLS certificate fingerprint cannot be combined with REALITY")
		}
		if main.CustomCA != "" {
			return errors.New("vless_xhttp: downloadSettings REALITY cannot be combined with main custom CA certificate")
		}
		if dl.SkipCertVerify != nil && *dl.SkipCertVerify {
			return errors.New("vless_xhttp: downloadSettings skipCertVerify cannot be combined with REALITY")
		}
	}
	return nil
}

func NewOutbound(ctx context.Context, router adapter.Router, logger log.ContextLogger, tag string, options option.VlessXHTTPOutboundOptions) (adapter.Outbound, error) {
	options.Server = strings.Trim(strings.TrimSpace(options.Server), "[]")
	outboundDialer, err := dialer.New(ctx, options.DialerOptions, options.ServerIsDomain())
	if err != nil {
		return nil, err
	}
	outboundResolver, err := mihomo_adapter.NewOutboundResolver(ctx, options.DialerOptions, outboundDialer)
	if err != nil {
		return nil, err
	}

	clientFP := options.ClientFingerprint
	if clientFP == "" {
		clientFP = options.ClientFingerprintAlt
	}
	certFP, browserFP, err := parseFingerprintStrict(options.Fingerprint, clientFP)
	if err != nil {
		return nil, err
	}
	if strings.EqualFold(browserFP, "none") {
		browserFP = ""
	}
	if options.RealityPublicKey != "" && browserFP == "" {
		browserFP = "chrome"
	}

	network, err := resolveNetwork(options.Network)
	if err != nil {
		return nil, err
	}

	customCA := strings.TrimSpace(options.Certificate)
	if customCA != "" {
		if !x509.NewCertPool().AppendCertsFromPEM([]byte(customCA)) {
			return nil, errors.New("vless_xhttp: failed to parse custom CA certificate PEM")
		}
	}
	if strings.TrimSpace(options.RealityPublicKey) != "" {
		if certFP != "" {
			return nil, errors.New("vless_xhttp: TLS certificate fingerprint cannot be combined with REALITY")
		}
		if customCA != "" {
			return nil, errors.New("vless_xhttp: custom CA certificate cannot be combined with REALITY")
		}
	}

	vlessOption := &outbound.VlessOption{
		BasicOption: outbound.BasicOption{
			IPVersion:      mihomo_adapter.MapDomainStrategy(options.DialerOptions),
			DialerForAPI:   mihomo_adapter.NewDialer(outboundDialer),
			Resolver:       outboundResolver,
			TargetResolver: mihomo_adapter.NewTargetResolver(ctx),
		},
		Name:              tag,
		Server:            options.Server,
		Port:              int(options.ServerPort),
		UUID:              options.UUID,
		Flow:              options.Flow,
		TLS:               options.TLS || options.RealityPublicKey != "",
		ALPN:              options.ALPN,
		UDP:               options.UDP,
		Network:           network,
		PacketEncoding:    options.PacketEncoding,
		Encryption:        strings.TrimSpace(options.Encryption),
		ServerName:        options.ServerName,
		Fingerprint:       certFP,
		CustomCA:          customCA,
		CustomCAOnly:      customCA != "",
		ClientFingerprint: browserFP,
		SkipCertVerify:    options.SkipCertVerify,
	}
	if options.ECHEnabled {
		vlessOption.ECHOpts = outbound.ECHOptions{
			Enable:   true,
			Config:   strings.TrimSpace(options.ECHConfig),
			Resolver: outboundResolver,
		}
	}
	if options.RealityPublicKey != "" {
		vlessOption.RealityOpts = outbound.RealityOptions{
			PublicKey: strings.TrimSpace(options.RealityPublicKey),
			ShortID:   strings.TrimSpace(options.RealityShortID),
		}
	}
	if network == "xhttp" {
		trimmedFlow := strings.TrimSpace(vlessOption.Flow)
		trimmedEnc := strings.TrimSpace(vlessOption.Encryption)
		if trimmedFlow != "" && (trimmedEnc == "" || strings.EqualFold(trimmedEnc, "none")) {
			return nil, fmt.Errorf("vless_xhttp: flow %q is not supported on xhttp without VLESS encryption", trimmedFlow)
		}
		vlessOption.XHTTPOpts = outbound.XHTTPOptions{
			Path:    options.XHTTPPath,
			Host:    options.XHTTPHost,
			Mode:    options.XHTTPMode,
			Headers: options.XHTTPHeaders,
		}
		if options.XHTTPReuse {
			vlessOption.XHTTPOpts.ReuseSettings = &outbound.XHTTPReuseSettings{
				MaxConnections: strconv.Itoa(options.XHTTPReuseMaxConns),
				MaxConcurrency: "0",
				CMaxReuseTimes: "0",
			}
		}
		if err := applyXHTTPExtraWithResolver(&vlessOption.XHTTPOpts, options.XHTTPExtra, outboundResolver); err != nil {
			return nil, err
		}
		if err := validateDownloadSettingsSecurity(vlessOption); err != nil {
			return nil, err
		}
	}

	proxy, err := outbound.NewVless(*vlessOption)
	if err != nil {
		return nil, err
	}

	out := &Outbound{
		Adapter: outboundAdapter.NewAdapterWithDialerOptions(boxConstant.TypeVlessXHTTP, tag, []string{N.NetworkTCP, N.NetworkUDP}, options.DialerOptions),
		ctx:     ctx,
		pool:    mihomo_adapter.NewProxyPool(proxy, func() (C.ProxyAdapter, error) { return outbound.NewVless(*vlessOption) }),
		logger:  logger,
	}

	out.uotClient = &uot.Client{
		Dialer:  (vlessXHTTPDialer)(out.createProxy),
		Version: uot.Version,
	}

	return out, nil
}

type vlessXHTTPDialer func(ctx context.Context, destination M.Socksaddr) (net.Conn, error)

func (d vlessXHTTPDialer) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	return d(ctx, destination)
}

func (d vlessXHTTPDialer) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, os.ErrInvalid
}

var (
	_ adapter.InterfaceUpdateListener = (*Outbound)(nil)
	_ adapter.IdleConnectionKeeper    = (*Outbound)(nil)
)

func (h *Outbound) InterfaceUpdated(context.Context) { h.pool.Reset() }

func (h *Outbound) SetKeepIdleConnections(keep bool) { h.pool.SetKeepIdleConnections(keep) }

func (h *Outbound) CloseIdleConnections() { h.pool.CloseIdle() }

func (h *Outbound) createProxy(ctx context.Context, destination M.Socksaddr) (net.Conn, error) {
	meta := &C.Metadata{
		NetWork: C.TCP,
		Host:    destination.AddrString(),
		DstPort: destination.Port,
	}
	if destination.IsIP() {
		meta.DstIP = destination.Addr
		meta.Host = ""
	}
	lease, err := h.pool.Acquire(ctx)
	if err != nil {
		return nil, err
	}
	defer lease.Release()
	conn, err := lease.Proxy().DialContext(lease.Context, meta)
	if err == nil && conn == nil {
		err = os.ErrInvalid
	}
	release, err := lease.FinishStream(conn, err, false)
	if err != nil {
		return nil, err
	}
	return releaseconn.New(conn, release), nil
}

func (h *Outbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = h.Tag()
	metadata.Destination = destination
	switch N.NetworkName(network) {
	case N.NetworkTCP:
		h.logger.InfoContext(ctx, "vless-xhttp outbound connection to ", destination)
		return h.createProxy(ctx, destination)
	case N.NetworkUDP:
		// ListenPacket prefers native UDP and already falls back to UoT.
		pc, err := h.ListenPacket(ctx, destination)
		if err != nil {
			return nil, err
		}
		return bufio.NewBindPacketConn(pc, destination), nil
	}
	return nil, os.ErrInvalid
}

func (h *Outbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	meta := &C.Metadata{
		NetWork: C.UDP,
		Host:    destination.AddrString(),
		DstPort: destination.Port,
	}
	if destination.IsIP() {
		meta.DstIP = destination.Addr
		meta.Host = ""
	}
	lease, err := h.pool.Acquire(ctx)
	if err != nil {
		return nil, err
	}
	pc, dialErr := lease.Proxy().ListenPacketContext(lease.Context, meta)
	if dialErr == nil && pc != nil {
		release, finishErr := lease.FinishStream(pc, nil, false)
		lease.Release()
		if finishErr != nil {
			return nil, finishErr
		}
		// mihomo resolved a domain destination into meta.DstIP and the
		// returned connection only accepts IP addresses; translate.
		return &trackedPacketConn{mihomo_adapter.WrapResolvedPacketConn(pc, meta, destination), release}, nil
	}
	probeErr := dialErr
	if probeErr == nil {
		probeErr = os.ErrInvalid
	}
	finishErr := lease.Finish(pc, probeErr, false)
	leaseCtxErr := lease.Context.Err()
	lease.Release()
	if finishErr != nil && (errors.Is(finishErr, net.ErrClosed) || leaseCtxErr != nil) {
		return nil, finishErr
	}
	if dialErr != nil {
		h.logger.DebugContext(ctx, "vless-xhttp native UDP unavailable, falling back to UoT: ", dialErr)
	} else {
		h.logger.DebugContext(ctx, "vless-xhttp native UDP returned nil, falling back to UoT")
	}
	if h.uotClient == nil {
		return nil, probeErr
	}
	ctx, metadata := adapter.ExtendContext(ctx)
	metadata.Outbound = h.Tag()
	metadata.Destination = destination
	h.logger.InfoContext(ctx, "vless-xhttp outbound UoT packet connection to ", destination)
	return h.uotClient.ListenPacket(ctx, destination)
}

type trackedPacketConn struct {
	net.PacketConn
	release func()
}

func (c *trackedPacketConn) Close() error {
	defer c.release()
	return c.PacketConn.Close()
}

func (c *trackedPacketConn) Upstream() any {
	return c.PacketConn
}

var _ adapter.Lifecycle = (*Outbound)(nil)

func (h *Outbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage == adapter.StartStateInitialize {
		h.pool.Start(h.ctx)
		scope.Add(h.Close)
	}
	return nil
}

func (h *Outbound) Close() error { return h.pool.Close(1500 * time.Millisecond) }
