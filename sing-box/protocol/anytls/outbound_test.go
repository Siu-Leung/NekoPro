package anytls

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"math"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
	"unsafe"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"

	anytls "github.com/anytls/sing-anytls"
	"github.com/anytls/sing-anytls/padding"
	"github.com/anytls/sing-anytls/session"
)

func TestMetadataHookSafetyAndUint16Guard(t *testing.T) {
	if !metadataHookSupported() {
		t.Fatal("expected metadataHookSupported() == true for bundled sing-anytls")
	}
	if sc := sessionClientOf(nil); sc != nil {
		t.Fatalf("sessionClientOf(nil) = %v, want nil", sc)
	}

	out := &Outbound{clientMetadata: "custom-client/1.0"}

	// Non-*session.Stream conn must be ignored without panic.
	c1, c2 := net.Pipe()
	defer c1.Close()
	defer c2.Close()
	out.rewriteClientMetadata(c1)
	out.rewriteClientMetadata(nil)

	// *session.Stream with nil sess must be ignored without panic.
	emptyStream := &session.Stream{}
	out.rewriteClientMetadata(emptyStream)

	// Build a valid session with a commandSettings frame in its buffer and verify rewrite.
	makeSettingsFrame := func(payload string) []byte {
		frame := make([]byte, 0, frameHeaderSize+len(payload))
		frame = append(frame, commandSettings, 0, 0, 0, 0)
		frame = binary.BigEndian.AppendUint16(frame, uint16(len(payload)))
		frame = append(frame, payload...)
		return frame
	}

	sess := &session.Session{}
	initialFrame := makeSettingsFrame("v=2\nclient=original\npadding-md5=abc")
	bufferPtr := (*[]byte)(unsafe.Add(unsafe.Pointer(sess), sessionBufferField.Offset))
	*bufferPtr = append([]byte(nil), initialFrame...)

	stream := &session.Stream{}
	*(**session.Session)(unsafe.Add(unsafe.Pointer(stream), streamSessionField.Offset)) = sess

	out.rewriteClientMetadata(stream)
	if !bytes.Contains(*bufferPtr, []byte("client=custom-client/1.0")) {
		t.Fatalf("expected rewritten metadata in buffer, got %q", string(*bufferPtr))
	}

	// Oversized metadata (> math.MaxUint16) must leave the buffer intact instead of truncating length.
	*bufferPtr = append([]byte(nil), initialFrame...)
	outOversized := &Outbound{clientMetadata: strings.Repeat("x", math.MaxUint16+10)}
	outOversized.rewriteClientMetadata(stream)
	if !bytes.Equal(*bufferPtr, initialFrame) {
		t.Fatalf("expected oversized metadata to leave buffer unchanged")
	}
}

func TestOutboundInterfaceUpdatedReplacesClientAndRespectsClose(t *testing.T) {
	ctx := context.Background()
	logger := log.NewNOPFactory().Logger()

	out := &Outbound{
		Adapter: outbound.NewAdapter(C.TypeAnyTLS, "anytls-test", []string{N.NetworkTCP, N.NetworkUDP}, nil),
		ctx:     ctx,
		clientOptions: anytls.ClientConfig{
			Password: "secret",
			DialOut: func(ctx context.Context) (net.Conn, error) {
				return nil, net.ErrClosed
			},
			Logger: logger,
		},
		clientMetadata: "nekopro/test",
		logger:         logger,
	}

	scope := adapter.NewScope(ctx, logger)
	if err := out.Start(adapter.StartStateInitialize, scope); err != nil {
		t.Fatalf("Start: %v", err)
	}

	out.clientAccess.RLock()
	firstClient := out.client
	firstSessionClient := out.sessionClient
	out.clientAccess.RUnlock()
	if firstClient == nil || firstSessionClient == nil {
		t.Fatalf("expected initialized client and sessionClient")
	}

	// InterfaceUpdated must replace the client and sessionClient with fresh instances.
	out.InterfaceUpdated(ctx)

	out.clientAccess.RLock()
	secondClient := out.client
	secondSessionClient := out.sessionClient
	out.clientAccess.RUnlock()
	if secondClient == nil || secondClient == firstClient {
		t.Fatal("expected InterfaceUpdated to create a new anytls.Client")
	}
	if secondSessionClient == nil || secondSessionClient == firstSessionClient {
		t.Fatal("expected InterfaceUpdated to update sessionClient")
	}

	// Closing scope must close the latest client and prevent further InterfaceUpdated/dials.
	if err := scope.Close(); err != nil {
		t.Fatalf("scope.Close: %v", err)
	}
	out.InterfaceUpdated(ctx)
	out.clientAccess.RLock()
	afterCloseClient := out.client
	out.clientAccess.RUnlock()
	if afterCloseClient != nil {
		t.Fatal("expected InterfaceUpdated after Close to be a no-op")
	}

	if _, err := out.DialContext(ctx, N.NetworkTCP, M.ParseSocksaddrHostPort("198.51.100.1", 443)); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("DialContext after Close err = %v, want net.ErrClosed", err)
	}
}

func TestOutboundConcurrentCloseWaitsAndPropagatesError(t *testing.T) {
	ctx := context.Background()
	logger := log.NewNOPFactory().Logger()

	out := &Outbound{
		Adapter: outbound.NewAdapter(C.TypeAnyTLS, "anytls-close-test", []string{N.NetworkTCP, N.NetworkUDP}, nil),
		ctx:     ctx,
		clientOptions: anytls.ClientConfig{
			Password: "secret",
			DialOut: func(ctx context.Context) (net.Conn, error) {
				return nil, net.ErrClosed
			},
			Logger: logger,
		},
		logger: logger,
	}

	if err := out.Start(adapter.StartStateInitialize, nil); err != nil {
		t.Fatalf("Start: %v", err)
	}

	sentinel := errors.New("anytls client close failure")
	entered := make(chan struct{})
	release := make(chan struct{})
	var closeCalls atomic.Int32
	out.closeClient = func(client *anytls.Client) error {
		closeCalls.Add(1)
		close(entered)
		<-release
		_ = client.Close()
		return sentinel
	}

	const callers = 4
	errCh := make(chan error, callers)
	var wg sync.WaitGroup
	for range callers {
		wg.Add(1)
		go func() {
			defer wg.Done()
			errCh <- out.Close()
		}()
	}

	select {
	case <-entered:
	case <-time.After(2 * time.Second):
		t.Fatal("client.Close did not start")
	}

	select {
	case err := <-errCh:
		t.Fatalf("concurrent Outbound.Close() returned early with %v", err)
	case <-time.After(50 * time.Millisecond):
	}

	close(release)
	wg.Wait()
	close(errCh)

	if got := closeCalls.Load(); got != 1 {
		t.Fatalf("client.Close called %d times, want 1", got)
	}
	for err := range errCh {
		if !errors.Is(err, sentinel) {
			t.Fatalf("Close() err = %v, want %v", err, sentinel)
		}
	}
}

type anytlsEchoHandler struct{}

func (anytlsEchoHandler) NewConnectionEx(ctx context.Context, conn net.Conn, source M.Socksaddr, destination M.Socksaddr, onClose N.CloseHandlerFunc) {
	defer func() {
		_ = conn.Close()
		if onClose != nil {
			onClose(nil)
		}
	}()
	buf := make([]byte, 1024)
	for {
		n, err := conn.Read(buf)
		if n > 0 {
			if _, wErr := conn.Write(buf[:n]); wErr != nil {
				return
			}
		}
		if err != nil {
			return
		}
	}
}

func TestOutboundStreamTrackingPreservesActiveStreamsAndRetiresWhenUnreferenced(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	logger := log.NewNOPFactory().Logger()

	svc, err := anytls.NewService(anytls.ServiceConfig{
		Users:         []anytls.User{{Name: "u1", Password: "secret"}},
		PaddingScheme: padding.DefaultPaddingScheme,
		Handler:       anytlsEchoHandler{},
		Logger:        logger,
	})
	if err != nil {
		t.Fatalf("NewService: %v", err)
	}

	out := &Outbound{
		Adapter: outbound.NewAdapter(C.TypeAnyTLS, "anytls-idle-test", []string{N.NetworkTCP, N.NetworkUDP}, nil),
		ctx:     ctx,
		clientOptions: anytls.ClientConfig{
			Password: "secret",
			DialOut: func(dialCtx context.Context) (net.Conn, error) {
				clientConn, serverConn := net.Pipe()
				go func() {
					_ = svc.NewConnection(ctx, serverConn, M.ParseSocksaddrHostPort("127.0.0.1", 12345), nil)
				}()
				return clientConn, nil
			},
			Logger: logger,
		},
		clientMetadata: "nekopro/test",
		logger:         logger,
	}

	var closedMu sync.Mutex
	closedClients := make(map[*anytls.Client]int)
	out.closeClient = func(client *anytls.Client) error {
		closedMu.Lock()
		closedClients[client]++
		closedMu.Unlock()
		return client.Close()
	}
	isClientClosed := func(client *anytls.Client) bool {
		closedMu.Lock()
		defer closedMu.Unlock()
		return closedClients[client] > 0
	}

	if err := out.Start(adapter.StartStateInitialize, nil); err != nil {
		t.Fatalf("Start: %v", err)
	}
	defer out.Close()

	out.clientAccess.RLock()
	gen1Client := out.client
	out.clientAccess.RUnlock()
	if gen1Client == nil {
		t.Fatal("expected initialized gen1 client")
	}

	dest := M.ParseSocksaddrHostPort("198.51.100.9", 443)
	stream1, err := out.DialContext(ctx, N.NetworkTCP, dest)
	if err != nil {
		t.Fatalf("DialContext stream1: %v", err)
	}
	if up, ok := stream1.(interface{ Upstream() any }); !ok || up.Upstream() == nil {
		t.Fatalf("expected stream1 wrapper Upstream(), got %T", stream1)
	}

	// Verify active stream traffic works BEFORE CloseIdleConnections / SetKeepIdleConnections(false).
	if _, err := stream1.Write([]byte("before-idle")); err != nil {
		t.Fatalf("stream1 Write before idle: %v", err)
	}
	buf := make([]byte, 11)
	if _, err := stream1.Read(buf); err != nil || string(buf) != "before-idle" {
		t.Fatalf("stream1 Read before idle = (%q, %v)", string(buf), err)
	}

	// (a) Calling CloseIdleConnections() and SetKeepIdleConnections(false) while stream1 is active
	// must NOT close gen1Client and must keep stream1 alive until stream1.Close().
	out.CloseIdleConnections()
	out.SetKeepIdleConnections(false)

	if isClientClosed(gen1Client) {
		t.Fatal("gen1Client was closed while stream1 was still active")
	}

	// Traffic on stream1 must continue working undisturbed!
	if _, err := stream1.Write([]byte("during-idle")); err != nil {
		t.Fatalf("stream1 Write after CloseIdleConnections: %v", err)
	}
	if _, err := stream1.Read(buf); err != nil || string(buf) != "during-idle" {
		t.Fatalf("stream1 Read after CloseIdleConnections = (%q, %v)", string(buf), err)
	}

	// Closing stream1 (including duplicate Close to verify sync.Once) must now retire and close gen1Client.
	_ = stream1.Close()
	_ = stream1.Close()
	if !isClientClosed(gen1Client) {
		t.Fatal("expected gen1Client closed once its last active stream closed")
	}

	// (b) Dialing while SetKeepIdleConnections(false) must create a fresh client and close it once the stream closes.
	probeStream, err := out.DialContext(ctx, N.NetworkTCP, dest)
	if err != nil {
		t.Fatalf("DialContext probeStream: %v", err)
	}
	out.clientAccess.RLock()
	gen2Client := out.client
	out.clientAccess.RUnlock()
	if gen2Client == nil || gen2Client == gen1Client {
		t.Fatal("expected fresh gen2Client for probe dial")
	}
	if isClientClosed(gen2Client) {
		t.Fatal("gen2Client closed while probeStream was still open")
	}

	_ = probeStream.Close()
	if !isClientClosed(gen2Client) {
		t.Fatal("expected gen2Client closed immediately when probeStream closed under SetKeepIdleConnections(false)")
	}
	out.clientAccess.RLock()
	detachedAfterProbe := out.client == nil
	out.clientAccess.RUnlock()
	if !detachedAfterProbe {
		t.Fatal("expected out.client detached after probeStream closed under SetKeepIdleConnections(false)")
	}
}
