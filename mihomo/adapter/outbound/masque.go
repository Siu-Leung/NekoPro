package outbound

import (
	"context"
	"crypto/ecdsa"
	"crypto/x509"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/metacubex/mihomo/common/atomic"
	"github.com/metacubex/mihomo/common/contextutils"
	"github.com/metacubex/mihomo/common/pool"
	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/component/resolver"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/dns"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/transport/masque"
	"github.com/metacubex/mihomo/transport/tuic/common"

	"github.com/metacubex/http"
	"github.com/metacubex/quic-go"
	"github.com/metacubex/tls"
	"github.com/yosida95/uritemplate/v3"
	"golang.org/x/sync/semaphore"
)

type masqueSession struct {
	ipConn    masque.IpConn
	cancel    context.CancelFunc
	closeOnce sync.Once
	closeFn   func()
}

func (s *masqueSession) close() {
	s.closeOnce.Do(func() {
		if s.cancel != nil {
			s.cancel()
		}
		if s.closeFn != nil {
			s.closeFn()
		}
	})
}

type Masque struct {
	*Base
	tlsConfig      *tls.Config
	quicConfig     *quic.Config
	tunDevice      ipStack
	resolver       resolver.Resolver
	targetResolver resolver.Resolver
	uri            string
	h2Transport    *http.Transport
	l4Client       *masque.L4Client

	runCtx        context.Context
	runCancel     context.CancelFunc
	runLock       *semaphore.Weighted
	closed        atomic.Bool
	running       atomic.Bool
	runDevice     atomic.Bool
	activeSession atomic.Pointer[masqueSession]
	tunReadOnce   sync.Once

	// testDialTunnel optionally overrides tunnel establishment in unit tests.
	testDialTunnel func(ctx context.Context) (io.Closer, masque.IpConn, error)

	option MasqueOption
}

type MasqueOption struct {
	BasicOption
	Name             string `proxy:"name"`
	Server           string `proxy:"server"`
	Port             int    `proxy:"port"`
	PrivateKey       string `proxy:"private-key"`
	PublicKey        string `proxy:"public-key"`
	Ip               string `proxy:"ip,omitempty"`
	Ipv6             string `proxy:"ipv6,omitempty"`
	URI              string `proxy:"uri,omitempty"`
	SNI              string `proxy:"sni,omitempty"`
	MTU              int    `proxy:"mtu,omitempty"`
	UDP              bool   `proxy:"udp,omitempty"`
	HandshakeTimeout int    `proxy:"handshake-timeout,omitempty"`
	SkipCertVerify   bool   `proxy:"skip-cert-verify,omitempty"`
	NameCertVerify   string `proxy:"name-cert-verify,omitempty"` // placeholder; MASQUE does not verify certificate names
	Network          string `proxy:"network,omitempty"`

	CongestionController string `proxy:"congestion-controller,omitempty"`
	CWND                 int    `proxy:"cwnd,omitempty"`
	BBRProfile           string `proxy:"bbr-profile,omitempty"`

	IPStack IPStackOption `proxy:"ip-stack,omitempty"`

	RemoteDnsResolve bool     `proxy:"remote-dns-resolve,omitempty"`
	Dns              []string `proxy:"dns,omitempty"`
	// TargetResolver optionally resolves proxied target domains when RemoteDnsResolve
	// is disabled, avoiding process-global resolver.DefaultResolver cross-talk across instances.
	TargetResolver resolver.Resolver `proxy:"-"`
}

func (option MasqueOption) Prefixes() ([]netip.Prefix, error) {
	localPrefixes := make([]netip.Prefix, 0, 2)
	if len(option.Ip) > 0 {
		if !strings.Contains(option.Ip, "/") {
			option.Ip = option.Ip + "/32"
		}
		if prefix, err := netip.ParsePrefix(option.Ip); err == nil {
			localPrefixes = append(localPrefixes, prefix)
		} else {
			return nil, fmt.Errorf("ip address parse error: %w", err)
		}
	}
	if len(option.Ipv6) > 0 {
		if !strings.Contains(option.Ipv6, "/") {
			option.Ipv6 = option.Ipv6 + "/128"
		}
		if prefix, err := netip.ParsePrefix(option.Ipv6); err == nil {
			localPrefixes = append(localPrefixes, prefix)
		} else {
			return nil, fmt.Errorf("ipv6 address parse error: %w", err)
		}
	}
	if len(localPrefixes) == 0 {
		return nil, errors.New("missing local address")
	}
	return localPrefixes, nil
}

func NewMasque(option MasqueOption) (*Masque, error) {
	if option.HandshakeTimeout < 0 {
		return nil, errors.New("masque handshake timeout must be non-negative")
	}
	if option.URI != "" {
		tmpl, err := uritemplate.New(option.URI)
		if err != nil {
			return nil, fmt.Errorf("invalid masque URI template: %w", err)
		}
		if len(tmpl.Varnames()) > 0 {
			return nil, errors.New("masque URI template variables (IP flow forwarding) are not supported")
		}
		if _, err := url.Parse(tmpl.Raw()); err != nil {
			return nil, fmt.Errorf("invalid masque URI: %w", err)
		}
	}
	option.IPStack.normalize()
	if err := option.IPStack.validate(); err != nil {
		return nil, err
	}
	targetResolver := option.TargetResolver
	if targetResolver == nil {
		targetResolver = option.BasicOption.TargetResolver
	}
	outbound := &Masque{
		Base: NewBase(BaseOption{
			Name:           option.Name,
			Addr:           net.JoinHostPort(option.Server, strconv.Itoa(option.Port)),
			Type:           C.Masque,
			ProviderName:   option.ProviderName,
			UDP:            option.UDP,
			Interface:      option.Interface,
			RoutingMark:    option.RoutingMark,
			Prefer:         option.IPVersion,
			Resolver:       option.Resolver,
			TargetResolver: targetResolver,
		}),
		targetResolver: targetResolver,
		runLock:        semaphore.NewWeighted(1),
	}
	outbound.dialer = option.NewDialer(outbound.DialOptions())

	ctx, cancel := context.WithCancel(context.Background())
	outbound.runCtx = ctx
	outbound.runCancel = cancel
	succeeded := false
	defer func() {
		if !succeeded {
			_ = outbound.Close()
		}
	}()

	privKeyB64, err := base64.StdEncoding.DecodeString(option.PrivateKey)
	if err != nil {
		return nil, fmt.Errorf("failed to decode private key: %v", err)
	}
	privKey, err := x509.ParseECPrivateKey(privKeyB64)
	if err != nil {
		return nil, fmt.Errorf("failed to parse private key: %v", err)
	}

	endpointPubKeyB64, err := base64.StdEncoding.DecodeString(option.PublicKey)
	if err != nil {
		return nil, fmt.Errorf("failed to decode public key: %v", err)
	}
	pubKey, err := x509.ParsePKIXPublicKey(endpointPubKeyB64)
	if err != nil {
		return nil, fmt.Errorf("failed to parse public key: %v", err)
	}
	ecPubKey, ok := pubKey.(*ecdsa.PublicKey)
	if !ok {
		return nil, fmt.Errorf("failed to assert public key as ECDSA")
	}

	l4proxy := option.Network == "h3-l4proxy"

	uri := option.URI
	if uri == "" {
		uri = masque.ConnectURI
	}
	outbound.uri = uri

	sni := option.SNI
	if sni == "" {
		sni = masque.ConnectSNI
		if l4proxy {
			sni = masque.L4ConnectSNI
		}
	}

	tlsConfig, err := masque.PrepareTlsConfig(privKey, ecPubKey, sni, option.SkipCertVerify)
	if err != nil {
		return nil, fmt.Errorf("failed to prepare TLS config: %v\n", err)
	}
	outbound.tlsConfig = tlsConfig

	if option.Network == "h2" {
		tlsConfig.NextProtos = []string{"h2"}
		// use h2c mode to disallow the net/http fallback to http1.1 when the server returns a not h2 ALPN
		//
		// Note that this usage is only applicable to our own net/http fork.
		// The standard library also needs to mask the tls.Conn type for the conn returned by DialTLSContext
		// see: https://github.com/golang/go/issues/79293#issuecomment-4426393534
		protocols := new(http.Protocols)
		protocols.SetUnencryptedHTTP2(true)
		outbound.h2Transport = &http.Transport{
			DialTLSContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
				c, err := outbound.dialer.DialContext(ctx, "tcp", outbound.addr)
				if err != nil {
					return nil, err
				}
				tlsConn := tls.Client(c, tlsConfig)
				err = tlsConn.HandshakeContext(ctx)
				if err != nil {
					_ = c.Close()
					return nil, err
				}
				return tlsConn, nil
			},
			Protocols: protocols,
			HTTP2: &http.HTTP2Config{
				SendPingTimeout: 30 * time.Second,
			},
		}
	}

	outbound.quicConfig = &quic.Config{
		EnableDatagrams:   true,
		InitialPacketSize: 1242,
		KeepAlivePeriod:   30 * time.Second,
	}

	outbound.option = option

	mtu := option.MTU
	if mtu == 0 {
		mtu = 1280
	} else if mtu < 576 || mtu > 65535 {
		return nil, fmt.Errorf("invalid masque mtu: %d (must be 0 or 576..65535)", mtu)
	}

	var has6 bool
	if l4proxy {
		outbound.l4Client = masque.NewL4Client(outbound.runCtx, outbound.dialQuic)
		if outbound.udp {
			log.Warnln("[Masque](%s) L4 proxy mode is not supported for UDP", outbound.name)
			outbound.udp = false
		}
		has6 = true // l4 proxy mode always has ipv6
	} else {
		prefixes, err := option.Prefixes()
		if err != nil {
			return nil, err
		}
		if len(prefixes) == 0 {
			return nil, errors.New("missing local address")
		}
		outbound.tunDevice, err = newIPStack(option.IPStack, prefixes, uint32(mtu))
		if err != nil {
			return nil, fmt.Errorf("create device: %w", err)
		}

		for _, address := range prefixes {
			if !address.Addr().Unmap().Is4() {
				has6 = true
				break
			}
		}
	}

	if option.RemoteDnsResolve && len(option.Dns) > 0 {
		if dns.ParseNameServer == nil {
			return nil, errors.New("masque remote DNS parser is not initialized")
		}
		nss, err := dns.ParseNameServer(option.Dns)
		if err != nil {
			return nil, err
		}
		var defaultBootstrap []dns.NameServer
		for i := range nss {
			if nss[i].Net == "system" || nss[i].Net == "dhcp" {
				return nil, fmt.Errorf("masque remote-dns-resolve does not allow %q DNS server", nss[i].Net)
			}
			nss[i].ProxyAdapter = outbound
			// Collect IP-literal nameservers (including DoH/H3 URLs like https://1.1.1.1/dns-query)
			// as in-tunnel bootstrap resolvers so domain-based servers never fall back to SystemResolver.
			host := nss[i].Addr
			if strings.Contains(host, "://") {
				if u, uErr := url.Parse(host); uErr == nil {
					host = u.Hostname()
				}
			} else if h, _, splitErr := net.SplitHostPort(host); splitErr == nil {
				host = h
			}
			if _, parseErr := netip.ParseAddr(strings.Trim(host, "[]")); parseErr == nil {
				defaultBootstrap = append(defaultBootstrap, nss[i])
			}
		}
		outbound.resolver = dns.NewResolver(dns.Config{
			Main:    nss,
			Default: defaultBootstrap,
			IPv6:    has6,
		})
	}

	succeeded = true
	return outbound, nil
}

func (w *Masque) dialQuic(ctx context.Context) (net.PacketConn, *quic.Conn, error) {
	// without ConnectionIDLength set, backend occasionally throws PROTOCOL_VIOLATION and that closes our connection
	pc, quicConn, err := common.DialQuic(ctx, w.addr, w.DialOptions(), w.dialer, w.tlsConfig, w.quicConfig, common.DialQuicOption{ConnectionIDLength: 20})
	if err != nil {
		return nil, nil, err
	}
	common.SetCongestionController(quicConn, w.option.CongestionController, w.option.CWND, w.option.BBRProfile)
	return pc, quicConn, nil
}

func (w *Masque) closedErr() error {
	if w.runCtx != nil && w.runCtx.Err() != nil {
		return w.runCtx.Err()
	}
	return net.ErrClosed
}

func (w *Masque) run(ctx context.Context) error {
	if w.closed.Load() || (w.runCtx != nil && w.runCtx.Err() != nil) {
		return w.closedErr()
	}
	if w.running.Load() {
		return nil
	}
	runCtx, cancel := context.WithCancel(ctx)
	stop := contextutils.AfterFunc(w.runCtx, cancel)
	defer func() {
		stop()
		cancel()
	}()

	if err := w.runLock.Acquire(runCtx, 1); err != nil {
		return err
	}
	releaseRunLock := true
	defer func() {
		if releaseRunLock {
			w.runLock.Release(1)
		}
	}()

	if w.closed.Load() || (w.runCtx != nil && w.runCtx.Err() != nil) {
		return w.closedErr()
	}

	// double-check like sync.Once
	if w.running.Load() {
		return nil
	}

	if w.option.HandshakeTimeout > 0 {
		resultCh := make(chan error, 1)
		releaseRunLock = false
		go func() {
			defer w.runLock.Release(1)

			handshakeTimeout := time.Duration(w.option.HandshakeTimeout) * time.Second
			handshakeCtx, handshakeCancel := context.WithTimeout(w.runCtx, handshakeTimeout)
			defer handshakeCancel()

			resultCh <- w.startLocked(handshakeCtx)
		}()

		select {
		case err := <-resultCh:
			return err
		case <-runCtx.Done():
			return runCtx.Err()
		}
	}

	return w.startLocked(runCtx)
}

func (w *Masque) startTunReaderOnce() {
	w.tunReadOnce.Do(func() {
		go func() {
			buf := pool.Get(pool.UDPBufferSize)
			defer pool.Put(buf)
			bufs := [][]byte{buf}
			sizes := []int{0}
			for w.runCtx.Err() == nil {
				n, err := w.tunDevice.Read(bufs, sizes, 0)
				if err != nil {
					if w.runCtx.Err() == nil {
						log.Errorln("[Masque](%s) error reading from TUN device: %v", w.name, err)
					}
					if session := w.activeSession.Load(); session != nil {
						session.cancel()
					}
					return
				}
				if n == 0 || sizes[0] <= 0 {
					continue
				}
				session := w.activeSession.Load()
				if session == nil {
					continue
				}
				icmp, err := session.ipConn.WritePacket(buf[:sizes[0]])
				if err != nil {
					if masqueSessionWriteFailed(err) {
						log.Errorln("[Masque](%s) connection closed while writing to IP connection: %v", w.name, err)
						w.activeSession.CompareAndSwap(session, nil)
						session.cancel()
						continue
					}
					log.Warnln("[Masque](%s) error writing to IP connection: %v, continuing...", w.name, err)
					continue
				}

				if len(icmp) > 0 {
					if _, err := w.tunDevice.Write([][]byte{icmp}, 0); err != nil {
						log.Warnln("[Masque](%s) error writing ICMP to TUN device: %v, continuing...", w.name, err)
					}
				}
			}
		}()
	})
}

func (w *Masque) startLocked(ctx context.Context) error {
	if w.closed.Load() || (w.runCtx != nil && w.runCtx.Err() != nil) {
		return w.closedErr()
	}

	if !w.runDevice.Load() {
		err := w.tunDevice.Start()
		if err != nil {
			return err
		}
		w.runDevice.Store(true)
	}

	var pc net.PacketConn
	var quicConn *quic.Conn
	var closer io.Closer
	var ipConn masque.IpConn
	var err error
	if w.testDialTunnel != nil {
		closer, ipConn, err = w.testDialTunnel(ctx)
		if err != nil {
			return err
		}
	} else if w.h2Transport != nil {
		closer, ipConn, err = masque.ConnectTunnelH2(ctx, w.h2Transport, w.uri)
		if err != nil {
			return err
		}
	} else {
		pc, quicConn, err = w.dialQuic(ctx)
		if err != nil {
			return err
		}

		closer, ipConn, err = masque.ConnectTunnel(ctx, quicConn, w.uri)
		if err != nil {
			_ = quicConn.CloseWithError(0, "connect tunnel failed")
			_ = pc.Close()
			return err
		}
	}

	if w.closed.Load() || (w.runCtx != nil && w.runCtx.Err() != nil) {
		_ = ipConn.Close()
		if closer != nil {
			_ = closer.Close()
		}
		if quicConn != nil {
			_ = quicConn.CloseWithError(0, "tunnel closed")
		}
		if pc != nil {
			_ = pc.Close()
		}
		return w.closedErr()
	}

	runCtx, runCancel := context.WithCancel(w.runCtx)
	var session *masqueSession
	session = &masqueSession{
		ipConn: ipConn,
		cancel: runCancel,
		closeFn: func() {
			w.activeSession.CompareAndSwap(session, nil)
			w.running.Store(false)
			_ = ipConn.Close()
			if closer != nil {
				_ = closer.Close()
			}
			if quicConn != nil {
				_ = quicConn.CloseWithError(0, "tunnel closed")
			}
			if pc != nil {
				_ = pc.Close()
			}
		},
	}
	w.activeSession.Store(session)
	w.running.Store(true)

	contextutils.AfterFunc(runCtx, session.close)

	w.startTunReaderOnce()

	go func() {
		defer runCancel()
		for runCtx.Err() == nil {
			buf, err := ipConn.ReadPacket()
			if err != nil {
				if masqueSessionWriteFailed(err) {
					log.Errorln("[Masque](%s) connection closed while reading from IP connection: %v", w.name, err)
					return
				}
				log.Warnln("[Masque](%s) error reading from IP connection: %v, continuing...", w.name, err)
				continue
			}
			if _, err := w.tunDevice.Write([][]byte{buf}, 0); err != nil {
				log.Errorln("[Masque](%s) error writing to TUN device: %v", w.name, err)
				return
			}
		}
	}()

	return nil
}

// Close implements C.ProxyAdapter
func (w *Masque) Close() error {
	if w.runCancel != nil {
		w.runCancel()
	}
	if w.runLock != nil {
		_ = w.runLock.Acquire(context.Background(), 1)
		defer w.runLock.Release(1)
	}
	if w.closed.Swap(true) {
		return nil
	}
	if session := w.activeSession.Swap(nil); session != nil {
		session.close()
	}
	w.running.Store(false)
	if w.h2Transport != nil {
		w.h2Transport.CloseIdleConnections()
	}
	if w.tunDevice != nil {
		_ = w.tunDevice.Close()
	}
	if w.l4Client != nil {
		_ = w.l4Client.Close()
	}
	if w.resolver != nil {
		closePrivateResolver(w.resolver)
	}
	return nil
}

func closePrivateResolver(r resolver.Resolver) {
	if r == nil {
		return
	}
	if closer, ok := r.(interface{ Close() error }); ok {
		_ = closer.Close()
		return
	}
	r.ResetConnection()
}

// effectiveTargetResolver selects the resolver for proxied target domains:
// in-tunnel DNS first (when RemoteDnsResolve is enabled), then the caller's
// instance-scoped TargetResolver, falling back to mihomo's DefaultResolver.
func (w *Masque) effectiveTargetResolver() resolver.Resolver {
	if w.resolver != nil {
		return w.resolver
	}
	if w.targetResolver != nil {
		return w.targetResolver
	}
	return resolver.DefaultResolver
}

func (w *Masque) dialContextL4(ctx context.Context, metadata *C.Metadata) (_ C.Conn, err error) {
	var conn net.Conn
	if !metadata.Resolved() || w.resolver != nil {
		r := w.effectiveTargetResolver()
		options := w.DialOptions()
		options = append(options, dialer.WithResolver(r))
		options = append(options, dialer.WithNetDialer(w.l4Client))
		conn, err = dialer.NewDialer(options...).DialContext(ctx, "tcp", metadata.RemoteAddress())
	} else {
		conn, err = w.l4Client.DialContext(ctx, "tcp", metadata.AddrPort().String())
	}
	if err != nil {
		return nil, err
	}
	if conn == nil {
		return nil, errors.New("conn is nil")
	}
	return NewConn(conn, w), nil
}

func (w *Masque) DialContext(ctx context.Context, metadata *C.Metadata) (_ C.Conn, err error) {
	if w.l4Client != nil {
		return w.dialContextL4(ctx, metadata)
	}
	var conn net.Conn
	if err = w.run(ctx); err != nil {
		return nil, err
	}
	if !metadata.Resolved() || w.resolver != nil {
		r := w.effectiveTargetResolver()
		options := w.DialOptions()
		options = append(options, dialer.WithResolver(r))
		options = append(options, dialer.WithNetDialer(ipStackNetDialer{stack: w.tunDevice}))
		conn, err = dialer.NewDialer(options...).DialContext(ctx, "tcp", metadata.RemoteAddress())
	} else {
		conn, err = w.tunDevice.DialTCP(ctx, "tcp", netip.AddrPort{}, metadata.AddrPort())
	}
	if err != nil {
		return nil, err
	}
	if conn == nil {
		return nil, errors.New("conn is nil")
	}
	return NewConn(conn, w), nil
}

func (w *Masque) ListenPacketContext(ctx context.Context, metadata *C.Metadata) (_ C.PacketConn, err error) {
	if w.l4Client != nil {
		return nil, errors.New("masque L4 proxy mode is not supported for UDP")
	}
	var pc net.PacketConn
	if err = w.run(ctx); err != nil {
		return nil, err
	}
	if err = w.ResolveUDP(ctx, metadata); err != nil {
		return nil, err
	}
	// The ipStack contract guarantees that a generic UDP wildcard supports both address families.
	pc, err = w.tunDevice.ListenUDP(ctx, "udp", netip.AddrPort{})
	if err != nil {
		return nil, err
	}
	if pc == nil {
		return nil, errors.New("packetConn is nil")
	}
	return NewPacketConn(pc, w), nil
}

func (w *Masque) ResolveUDP(ctx context.Context, metadata *C.Metadata) error {
	if (!metadata.Resolved() || w.resolver != nil) && metadata.Host != "" {
		r := w.effectiveTargetResolver()
		ip, err := resolveIPWithResolver(ctx, metadata.Host, w.prefer, r)
		if err != nil {
			return fmt.Errorf("can't resolve ip: %w", err)
		}
		metadata.DstIP = ip
	}
	return nil
}

// ProxyInfo implements C.ProxyAdapter
func (w *Masque) ProxyInfo() C.ProxyInfo {
	info := w.Base.ProxyInfo()
	info.DialerProxy = w.option.DialerProxy
	return info
}

// IsL3Protocol implements C.ProxyAdapter
func (w *Masque) IsL3Protocol(metadata *C.Metadata) bool {
	return true
}

func masqueSessionWriteFailed(err error) bool {
	return errors.Is(err, net.ErrClosed) || errors.Is(err, io.ErrClosedPipe) ||
		errors.Is(err, syscall.ENETUNREACH) || errors.Is(err, syscall.ENETDOWN) ||
		errors.Is(err, syscall.EADDRNOTAVAIL) || errors.Is(err, syscall.EINVAL) || errors.Is(err, syscall.EPERM)
}
