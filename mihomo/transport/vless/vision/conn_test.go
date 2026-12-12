package vision

import (
	"bytes"
	"encoding/binary"
	"io"
	"net"
	"strings"
	"sync"
	"testing"

	"github.com/gofrs/uuid/v5"
	"github.com/metacubex/mihomo/common/buf"
	N "github.com/metacubex/mihomo/common/net"
)

type chunkConn struct {
	net.Conn
	mu     sync.Mutex
	reader *bytes.Reader
	closed bool
}

func (c *chunkConn) Read(p []byte) (int, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed {
		return 0, io.EOF
	}
	return c.reader.Read(p)
}

func (c *chunkConn) Write(p []byte) (int, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed {
		return 0, io.ErrClosedPipe
	}
	return len(p), nil
}

func (c *chunkConn) Close() error {
	c.mu.Lock()
	c.closed = true
	c.mu.Unlock()
	return nil
}

func buildZeroContentPaddingStream(userUUID uuid.UUID, frames int) []byte {
	var out bytes.Buffer
	out.Write(userUUID.Bytes())
	for i := 0; i < frames; i++ {
		out.WriteByte(commandPaddingContinue)
		var lens [4]byte
		binary.BigEndian.PutUint16(lens[0:2], 0)
		binary.BigEndian.PutUint16(lens[2:4], 1)
		out.Write(lens[:])
		out.WriteByte(0xAA)
	}
	return out.Bytes()
}

func TestVisionReadBufferRejectsExcessiveEmptyPaddingFrames(t *testing.T) {
	u := uuid.Must(uuid.NewV4())
	payload := buildZeroContentPaddingStream(u, maxZeroContentPaddingFrames+5)
	cc := &chunkConn{reader: bytes.NewReader(payload)}
	ext := N.NewExtendedConn(cc)
	vc := &Conn{
		Conn:                 cc,
		ExtendedReader:       ext,
		ExtendedWriter:       ext,
		userUUID:             u,
		readRemainingContent: -1,
		readRemainingPadding: -1,
		readFilterUUID:       true,
		readProcess:          true,
		isTLS:                true,
	}

	b := buf.NewSize(2048)
	defer b.Release()
	err := vc.ReadBuffer(b)
	if err == nil || !strings.Contains(err.Error(), "too many consecutive empty padding frames") {
		t.Fatalf("expected empty padding cap error, got %v", err)
	}
}

func TestVisionConcurrentFilterAndCloseRaceFree(t *testing.T) {
	u := uuid.Must(uuid.NewV4())
	var stream bytes.Buffer
	stream.Write(u.Bytes())
	stream.WriteByte(commandPaddingEnd)
	var lens [4]byte
	binary.BigEndian.PutUint16(lens[0:2], 4)
	binary.BigEndian.PutUint16(lens[2:4], 0)
	stream.Write(lens[:])
	stream.WriteString("test")

	cc := &chunkConn{reader: bytes.NewReader(stream.Bytes())}
	ext := N.NewExtendedConn(cc)
	vc := &Conn{
		Conn:                 cc,
		ExtendedReader:       ext,
		ExtendedWriter:       ext,
		userUUID:             u,
		readRemainingContent: -1,
		readRemainingPadding: -1,
		readFilterUUID:       true,
		readProcess:          true,
		packetsToFilter:      8,
	}

	var wg sync.WaitGroup
	wg.Add(3)
	go func() {
		defer wg.Done()
		b := buf.NewSize(1024)
		defer b.Release()
		_ = vc.ReadBuffer(b)
	}()
	go func() {
		defer wg.Done()
		vc.FilterTLS([]byte("hello"))
		_ = vc.ReaderReplaceable()
		_ = vc.WriterReplaceable()
	}()
	go func() {
		defer wg.Done()
		_ = vc.Close()
	}()
	wg.Wait()
}
