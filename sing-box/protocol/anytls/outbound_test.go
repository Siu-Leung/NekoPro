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
