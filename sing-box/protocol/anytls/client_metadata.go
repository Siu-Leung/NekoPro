package anytls

import (
	"encoding/binary"
	"math"
	"net"
	"reflect"
	"strings"
	"sync"
	"unsafe"

	"github.com/sagernet/sing/common"

	anytls "github.com/anytls/sing-anytls"
	"github.com/anytls/sing-anytls/session"
)

const (
	commandSettings = 4
	frameHeaderSize = 7
)

var (
	clientSessionField, clientSessionFound     = reflect.TypeFor[anytls.Client]().FieldByName("sessionClient")
	streamSessionField, streamSessionFound     = reflect.TypeFor[session.Stream]().FieldByName("sess")
	sessionConnLockField, sessionConnLockFound = reflect.TypeFor[session.Session]().FieldByName("connLock")
	sessionBufferField, sessionBufferFound     = reflect.TypeFor[session.Session]().FieldByName("buffer")
)

// metadataHookSupported reports whether the internal layout used by
// rewriteClientMetadata handles are still present with matching field types.
// If the underlying sing-anytls version changes its struct layout or types,
// unsafe access must be disabled rather than silently reading wrong memory.
func metadataHookSupported() bool {
	return clientSessionFound && clientSessionField.Type == reflect.TypeFor[*session.Client]() &&
		streamSessionFound && streamSessionField.Type == reflect.TypeFor[*session.Session]() &&
		sessionConnLockFound && sessionConnLockField.Type == reflect.TypeFor[sync.Mutex]() &&
		sessionBufferFound && sessionBufferField.Type == reflect.TypeFor[[]byte]()
}

func sessionClientOf(client *anytls.Client) *session.Client {
	if client == nil || !metadataHookSupported() {
		return nil
	}
	return *(**session.Client)(unsafe.Add(unsafe.Pointer(client), clientSessionField.Offset))
}

func (h *Outbound) rewriteClientMetadata(conn net.Conn) {
	if h.clientMetadata == "" || !metadataHookSupported() {
		return
	}
	stream, ok := conn.(*session.Stream)
	if !ok || stream == nil {
		return
	}
	sess := *(**session.Session)(unsafe.Add(unsafe.Pointer(stream), streamSessionField.Offset))
	if sess == nil {
		return
	}
	connLock := (*sync.Mutex)(unsafe.Add(unsafe.Pointer(sess), sessionConnLockField.Offset))
	bufferPointer := (*[]byte)(unsafe.Add(unsafe.Pointer(sess), sessionBufferField.Offset))
	connLock.Lock()
	defer connLock.Unlock()
	buffer := *bufferPointer
	offset := 0
	for offset+frameHeaderSize <= len(buffer) {
		dataLength := int(binary.BigEndian.Uint16(buffer[offset+5 : offset+7]))
		frameEnd := offset + frameHeaderSize + dataLength
		if frameEnd > len(buffer) {
			return
		}
		if buffer[offset] == commandSettings {
			data := []byte(strings.Join(common.Map(strings.Split(string(buffer[offset+frameHeaderSize:frameEnd]), "\n"), func(line string) string {
				if strings.HasPrefix(line, "client=") {
					return "client=" + h.clientMetadata
				}
				return line
			}), "\n"))
			if len(data) > math.MaxUint16 {
				return
			}
			newBuffer := make([]byte, 0, offset+frameHeaderSize+len(data)+len(buffer)-frameEnd)
			newBuffer = append(newBuffer, buffer[:offset+5]...)
			newBuffer = binary.BigEndian.AppendUint16(newBuffer, uint16(len(data)))
			newBuffer = append(newBuffer, data...)
			newBuffer = append(newBuffer, buffer[frameEnd:]...)
			*bufferPointer = newBuffer
			return
		}
		offset = frameEnd
	}
}
