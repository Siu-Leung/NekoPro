package ssh

import (
	"bytes"
	"context"
	"encoding/base64"
	"errors"
	"math/rand"
	"net"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/dialer"
	"github.com/sagernet/sing-box/common/releaseconn"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service/filemanager"

	"golang.org/x/crypto/ssh"
)

func RegisterOutbound(registry *outbound.Registry) {
	outbound.Register[option.SSHOutboundOptions](registry, C.TypeSSH, NewOutbound)
}

var (
	_ adapter.InterfaceUpdateListener = (*Outbound)(nil)
	_ adapter.IdleConnectionKeeper    = (*Outbound)(nil)
	_ adapter.OutboundWithMultiplex   = (*Outbound)(nil)
)

type Outbound struct {
	outbound.Adapter
	ctx               context.Context
	logger            logger.ContextLogger
	dialer            N.Dialer
	serverAddr        M.Socksaddr
	user              string
	hostKey           []ssh.PublicKey
	hostKeyAlgorithms []string
	cipher            []string
	mac               []string
	kexAlgorithm      []string
	clientVersion     string
	authMethod        []ssh.AuthMethod
	clientAccess      sync.Mutex
	connecting        *sshHandshake
	cancelHandshake   context.CancelFunc
	closed            bool
	clientConn        net.Conn
	client            *ssh.Client
	clientAttempt     *sshHandshake
	clientKeepSession bool
	streams           int
	closeIdle         bool
}

func NewOutbound(ctx context.Context, router adapter.Router, logger log.ContextLogger, tag string, options option.SSHOutboundOptions) (adapter.Outbound, error) {
	outboundDialer, err := dialer.New(ctx, options.DialerOptions, options.ServerIsDomain())
	if err != nil {
		return nil, err
	}
	outbound := &Outbound{
		Adapter:           outbound.NewAdapterWithDialerOptions(C.TypeSSH, tag, []string{N.NetworkTCP}, options.DialerOptions),
		ctx:               ctx,
		logger:            logger,
		dialer:            outboundDialer,
		serverAddr:        options.ServerOptions.Build(),
		user:              options.User,
		hostKeyAlgorithms: options.HostKeyAlgorithms,
		cipher:            options.Cipher,
		mac:               options.MAC,
		kexAlgorithm:      options.KexAlgorithm,
		clientVersion:     options.ClientVersion,
	}
	if outbound.serverAddr.Port == 0 {
		outbound.serverAddr.Port = 22
	}
	if outbound.user == "" {
		outbound.user = "root"
	}
	if outbound.clientVersion == "" {
		outbound.clientVersion = randomVersion()
	}
	if options.Password != "" {
		outbound.authMethod = append(outbound.authMethod, ssh.Password(options.Password))
	}
	if len(options.PrivateKey) > 0 || options.PrivateKeyPath != "" {
		var privateKey []byte
		if len(options.PrivateKey) > 0 {
			privateKey = []byte(strings.Join(options.PrivateKey, "\n"))
		} else {
			var err error
			privateKey, err = filemanager.ReadFile(ctx, os.ExpandEnv(options.PrivateKeyPath))
			if err != nil {
				return nil, E.Cause(err, "read private key")
			}
		}
		var signer ssh.Signer
		var err error
		if options.PrivateKeyPassphrase == "" {
			signer, err = ssh.ParsePrivateKey(privateKey)
		} else {
			signer, err = ssh.ParsePrivateKeyWithPassphrase(privateKey, []byte(options.PrivateKeyPassphrase))
		}
		if err != nil {
			return nil, E.Cause(err, "parse private key")
		}
		outbound.authMethod = append(outbound.authMethod, ssh.PublicKeys(signer))
	}
	if len(options.HostKey) > 0 {
		for _, hostKey := range options.HostKey {
			key, _, _, _, err := ssh.ParseAuthorizedKey([]byte(hostKey))
			if err != nil {
				return nil, E.Cause(err, "parse host key: ", hostKey)
			}
			outbound.hostKey = append(outbound.hostKey, key)
		}
	}
	if len(outbound.hostKey) == 0 {
		return nil, E.New("ssh outbound requires at least one host_key")
	}
	return outbound, nil
}

func randomVersion() string {
	version := "SSH-2.0-OpenSSH_"
	if rand.Intn(2) == 0 {
		version += "7." + strconv.Itoa(rand.Intn(10))
	} else {
		version += "8." + strconv.Itoa(rand.Intn(9))
	}
	return version
}

// sshHandshake is one shared handshake attempt. err, client, and waiters are
// accessed under clientAccess.
type sshHandshake struct {
	done    chan struct{}
	err     error
	client  *ssh.Client
	waiters int
}

func (s *Outbound) connect(ctx context.Context) (*ssh.Client, error) {
	for {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		s.clientAccess.Lock()
		if s.closed {
			s.clientAccess.Unlock()
			return nil, net.ErrClosed
		}
		if s.client != nil {
			s.streams++
			client := s.client
			s.clientAccess.Unlock()
			return client, nil
		}
		attempt := s.connecting
		if attempt == nil {
			// The handshake is shared by every concurrent caller, so it is bound to
			// the outbound lifetime rather than to whichever request started it;
			// each caller only stops waiting when its own ctx is done.
			attempt = &sshHandshake{done: make(chan struct{}), waiters: 1}
			dialCtx, cancel := context.WithTimeout(s.lifetimeContext(), C.TCPTimeout)
			s.connecting, s.cancelHandshake = attempt, cancel
			s.clientAccess.Unlock()
			go s.runHandshake(dialCtx, cancel, attempt)
		} else {
			attempt.waiters++
			s.clientAccess.Unlock()
		}
		select {
		case <-attempt.done:
			s.clientAccess.Lock()
			attempt.waiters--
			if attempt.waiters == 0 && s.clientAttempt == attempt {
				s.clientAttempt = nil
			}
			attemptErr := attempt.err
			if attemptErr == nil && !s.closed && s.client != nil {
				s.streams++
				client := s.client
				s.clientAccess.Unlock()
				return client, nil
			}
			s.clientAccess.Unlock()
			if attemptErr != nil {
				return nil, attemptErr
			}
		case <-ctx.Done():
			var orphanConn net.Conn
			s.clientAccess.Lock()
			attempt.waiters--
			if attempt.waiters == 0 && s.clientAttempt == attempt {
				s.clientAttempt = nil
			}
			if s.closeIdle && !s.clientKeepSession && attempt.waiters == 0 && attempt.client != nil && s.client == attempt.client && s.streams == 0 {
				orphanConn = s.clientConn
				s.client, s.clientConn, s.clientAttempt, s.clientKeepSession = nil, nil, nil, false
			}
			s.clientAccess.Unlock()
			if orphanConn != nil {
				_ = common.Close(orphanConn)
			}
			return nil, ctx.Err()
		}
	}
}

func (s *Outbound) lifetimeContext() context.Context {
	if s.ctx == nil {
		return context.Background()
	}
	return s.ctx
}

func (s *Outbound) runHandshake(dialCtx context.Context, cancel context.CancelFunc, attempt *sshHandshake) {
	client, conn, err := s.handshake(dialCtx)
	s.clientAccess.Lock()
	var abandonIdle bool
	if s.connecting == attempt {
		if err == nil {
			err = dialCtx.Err()
		}
		if err == nil && s.closeIdle && attempt.waiters == 0 {
			abandonIdle = true
		}
		if err == nil && !abandonIdle {
			// Publish client before waking waiters so they claim it immediately.
			attempt.client = client
			s.clientConn, s.client, s.clientAttempt, s.clientKeepSession, s.streams = conn, client, attempt, false, 0
		}
		s.connecting, s.cancelHandshake = nil, nil
		attempt.err = err
		close(attempt.done)
	} else {
		// reset() already failed this attempt and closed done.
		err = net.ErrClosed
	}
	cancel()
	if err != nil || abandonIdle {
		s.clientAccess.Unlock()
		if conn != nil {
			_ = conn.Close()
		}
		return
	}
	s.clientAccess.Unlock()
	stopKeepalive := make(chan struct{})
	go func() {
		const keepaliveInterval = 20 * time.Second
		const keepaliveTimeout = 10 * time.Second
		ticker := time.NewTicker(keepaliveInterval)
		defer ticker.Stop()
		for {
			select {
			case <-stopKeepalive:
				return
			case <-ticker.C:
			}
			probeDone := make(chan error, 1)
			go func() {
				_, _, probeErr := client.SendRequest("keepalive@openssh.com", true, nil)
				probeDone <- probeErr
			}()
			timer := time.NewTimer(keepaliveTimeout)
			select {
			case <-stopKeepalive:
				timer.Stop()
				return
			case probeErr := <-probeDone:
				timer.Stop()
				if probeErr != nil {
					_ = conn.Close()
					return
				}
			case <-timer.C:
				_ = conn.Close()
				return
			}
		}
	}()
	go func() {
		client.Wait()
		close(stopKeepalive)
		_ = conn.Close()
		s.clientAccess.Lock()
		if s.client == client {
			s.client, s.clientConn, s.clientAttempt, s.streams = nil, nil, nil, 0
		}
		s.clientAccess.Unlock()
	}()
}

func (s *Outbound) handshake(ctx context.Context) (*ssh.Client, net.Conn, error) {
	conn, err := s.dialer.DialContext(adapter.ContextForMultiplexSession(ctx), N.NetworkTCP, s.serverAddr)
	if err != nil {
		return nil, nil, err
	}
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stop()
	config := &ssh.ClientConfig{
		User:              s.user,
		Auth:              s.authMethod,
		ClientVersion:     s.clientVersion,
		HostKeyAlgorithms: s.hostKeyAlgorithms,
		HostKeyCallback: func(hostname string, remote net.Addr, key ssh.PublicKey) error {
			if len(s.hostKey) == 0 {
				return E.New("ssh host key verification failed: no host_key configured")
			}
			serverKey := key.Marshal()
			for _, hostKey := range s.hostKey {
				if bytes.Equal(serverKey, hostKey.Marshal()) {
					return nil
				}
			}
			return E.New("host key mismatch, server send ", key.Type(), " ", base64.StdEncoding.EncodeToString(serverKey))
		},
	}
	if len(s.cipher) > 0 {
		config.Ciphers = s.cipher
	}
	if len(s.mac) > 0 {
		config.MACs = s.mac
	}
	if len(s.kexAlgorithm) > 0 {
		config.KeyExchanges = s.kexAlgorithm
	}
	clientConn, chans, reqs, err := ssh.NewClientConn(conn, s.serverAddr.String(), config)
	if err != nil {
		return nil, conn, E.Cause(err, "connect to ssh server")
	}
	return ssh.NewClient(clientConn, chans, reqs), conn, nil
}

func (s *Outbound) reset(permanent bool) error {
	s.clientAccess.Lock()
	s.closed = s.closed || permanent
	if s.connecting != nil {
		s.cancelHandshake()
		s.connecting.err = net.ErrClosed
		close(s.connecting.done)
		s.connecting, s.cancelHandshake = nil, nil
	}
	conn := s.clientConn
	s.client, s.clientConn, s.clientAttempt, s.clientKeepSession, s.streams = nil, nil, nil, false, 0
	s.clientAccess.Unlock()
	return common.Close(conn)
}

func (s *Outbound) invalidateClient(client *ssh.Client) {
	s.clientAccess.Lock()
	if s.client != client {
		s.clientAccess.Unlock()
		return
	}
	conn := s.clientConn
	s.client, s.clientConn, s.clientAttempt, s.clientKeepSession, s.streams = nil, nil, nil, false, 0
	s.clientAccess.Unlock()
	_ = common.Close(conn)
}

func shouldInvalidateSSHClient(ctx context.Context, err error) bool {
	if err == nil {
		return false
	}
	// An explicit SSH OpenChannelError proves the server replied over a healthy session.
	var openErr *ssh.OpenChannelError
	if errors.As(err, &openErr) {
		return false
	}
	if errors.Is(err, context.Canceled) || errors.Is(ctx.Err(), context.Canceled) {
		return false
	}
	return true
}

func (s *Outbound) InterfaceUpdated(context.Context) { _ = s.reset(false) }

func (s *Outbound) MultiplexEnabled() bool {
	return true
}

func (s *Outbound) SetKeepIdleConnections(keep bool) {
	s.clientAccess.Lock()
	s.closeIdle = !keep
	s.clientAccess.Unlock()
	if !keep {
		s.CloseIdleConnections()
	}
}

func (s *Outbound) CloseIdleConnections() {
	s.clientAccess.Lock()
	if s.client == nil || s.streams > 0 || (s.clientAttempt != nil && s.clientAttempt.waiters > 0) {
		s.clientAccess.Unlock()
		return
	}
	clientConn := s.clientConn
	s.client = nil
	s.clientConn = nil
	s.clientAttempt = nil
	s.clientKeepSession = false
	s.clientAccess.Unlock()
	common.Close(clientConn)
}

func (s *Outbound) releaseStream(client *ssh.Client, keepSession bool) {
	s.clientAccess.Lock()
	if s.client != client {
		s.clientAccess.Unlock()
		return
	}
	s.streams--
	if keepSession {
		s.clientKeepSession = true
	}
	if !s.closeIdle || keepSession || s.streams > 0 || (s.clientAttempt != nil && s.clientAttempt.waiters > 0) {
		s.clientAccess.Unlock()
		return
	}
	clientConn := s.clientConn
	s.client = nil
	s.clientConn = nil
	s.clientAttempt = nil
	s.clientKeepSession = false
	s.clientAccess.Unlock()
	common.Close(clientConn)
}

func (s *Outbound) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage != adapter.StartStateInitialize {
		return nil
	}
	scope.Add(func() error {
		return s.reset(true)
	})
	return nil
}

func (s *Outbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	client, err := s.connect(ctx)
	if err != nil {
		return nil, err
	}
	conn, err := client.DialContext(ctx, network, destination.String())
	if err != nil {
		if shouldInvalidateSSHClient(ctx, err) {
			s.invalidateClient(client)
		} else {
			s.releaseStream(client, false)
		}
		return nil, err
	}
	keepSession := adapter.KeepSessionFromContext(ctx)
	return &chanConnWrapper{Conn: conn, onClose: func() { s.releaseStream(client, keepSession) }}, nil
}

func (s *Outbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, os.ErrInvalid
}

type chanConnWrapper struct {
	net.Conn
	closeOnce sync.Once
	onClose   func()
}

func (c *chanConnWrapper) Close() error {
	err := c.Conn.Close()
	c.closeOnce.Do(c.onClose)
	return err
}

// CloseWrite forwards the half-close to the SSH channel (sending EOF) so the
// router keeps reading the server's response instead of closing the stream.
func (c *chanConnWrapper) CloseWrite() error {
	return releaseconn.CloseWrite(c.Conn, c.Close)
}

func (c *chanConnWrapper) SetDeadline(t time.Time) error {
	return os.ErrInvalid
}

func (c *chanConnWrapper) SetReadDeadline(t time.Time) error {
	return os.ErrInvalid
}

func (c *chanConnWrapper) SetWriteDeadline(t time.Time) error {
	return os.ErrInvalid
}
