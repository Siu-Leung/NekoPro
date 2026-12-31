package vision

import (
	"bytes"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"
	"sync/atomic"
	"unsafe"

	"github.com/metacubex/mihomo/common/buf"
	N "github.com/metacubex/mihomo/common/net"
	"github.com/metacubex/mihomo/log"

	"github.com/gofrs/uuid/v5"
)

var (
	_ N.ExtendedConn = (*Conn)(nil)
)

const maxZeroContentPaddingFrames = 64

type Conn struct {
	net.Conn // should be *vless.Conn
	N.ExtendedReader
	N.ExtendedWriter
	userUUID uuid.UUID

	// [*tls.Conn] or other tls-like [net.Conn]'s internal variables
	netConn  net.Conn      // tlsConn.NetConn()
	input    *bytes.Reader // &tlsConn.input or nil
	rawInput *bytes.Buffer // &tlsConn.rawInput or nil

	filterMu                   sync.Mutex
	packetsToFilter            int
	isTLS                      bool
	isTLS12orAbove             bool
	enableXTLS                 bool
	cipher                     uint16
	remainingServerHello       uint16
	readRemainingBuffer        *buf.Buffer
	readRemainingContent       int
	readRemainingPadding       int
	readProcess                atomic.Bool
	readFilterUUID             atomic.Bool
	readLastCommand            byte
	writeFilterApplicationData atomic.Bool
	writeDirect                atomic.Bool
	writeOnceUserUUID          []byte

	// Atomic mirrors for lock-free Close()/Upstream()/Replaceable checks from concurrent goroutines.
	readerDirect atomic.Bool
	writerDirect atomic.Bool
}

func (vc *Conn) Read(b []byte) (int, error) {
	if vc.readProcess.Load() {
		buffer := buf.With(b)
		err := vc.ReadBuffer(buffer)
		if unsafe.SliceData(buffer.Bytes()) != unsafe.SliceData(b) { // buffer.Bytes() not at the beginning of b
			copy(b, buffer.Bytes())
		}
		return buffer.Len(), err
	}
	return vc.ExtendedReader.Read(b)
}

func (vc *Conn) ReadBuffer(buffer *buf.Buffer) error {
	zeroContentFrames := 0
	for {
		if vc.readRemainingBuffer != nil {
			_, err := buffer.ReadOnceFrom(vc.readRemainingBuffer)
			if vc.readRemainingBuffer.IsEmpty() {
				vc.readRemainingBuffer.Release()
				vc.readRemainingBuffer = nil
			}
			return err
		}
		if vc.readRemainingContent > 0 {
			readSize := xrayBufSize          // at least read xrayBufSize
			if buffer.FreeLen() > readSize { // input buffer larger than xrayBufSize, read as much as possible
				readSize = buffer.FreeLen()
			}
			if readSize > vc.readRemainingContent { // don't read out of bounds
				readSize = vc.readRemainingContent
			}

			readBuffer := buffer
			if buffer.FreeLen() < readSize {
				readBuffer = buf.NewSize(readSize)
				vc.readRemainingBuffer = readBuffer
			}
			n, err := vc.ExtendedReader.Read(readBuffer.FreeBytes()[:readSize])
			readBuffer.Truncate(n)
			vc.readRemainingContent -= n
			vc.FilterTLS(readBuffer.Bytes())
			if vc.readRemainingBuffer != nil {
				_, innerErr := buffer.ReadOnceFrom(vc.readRemainingBuffer)
				if vc.readRemainingBuffer.IsEmpty() {
					vc.readRemainingBuffer.Release()
					vc.readRemainingBuffer = nil
				}
				if err == nil {
					err = innerErr
				}
			}
			return err
		}
		if vc.readRemainingPadding > 0 {
			n, err := io.CopyN(io.Discard, vc.ExtendedReader, int64(vc.readRemainingPadding))
			vc.readRemainingPadding -= int(n)
			if err != nil {
				return err
			}
		}
		if vc.readProcess.Load() {
			switch vc.readLastCommand {
			case commandPaddingContinue:
				//if vc.isTLS || vc.packetsToFilter > 0 {
				need := PaddingHeaderLen
				if !vc.readFilterUUID.Load() {
					need = PaddingHeaderLen - uuid.Size
				}
				var header []byte
				if buffer.FreeLen() < need {
					header = make([]byte, need)
				} else {
					header = buffer.FreeBytes()[:need]
				}
				_, err := io.ReadFull(vc.ExtendedReader, header)
				if err != nil {
					return err
				}
				if vc.readFilterUUID.Load() {
					vc.readFilterUUID.Store(false)
					if !bytes.Equal(vc.userUUID.Bytes(), header[:uuid.Size]) {
						err = fmt.Errorf("XTLS Vision server responded unknown UUID: %s", uuid.FromBytesOrNil(header[:uuid.Size]))
						log.Errorln("%s", err.Error())
						return err
					}
					header = header[uuid.Size:]
				}
				vc.readRemainingPadding = int(binary.BigEndian.Uint16(header[3:]))
				vc.readRemainingContent = int(binary.BigEndian.Uint16(header[1:]))
				vc.readLastCommand = header[0]
				log.Debugln("XTLS Vision read padding: command=%d, payloadLen=%d, paddingLen=%d",
					vc.readLastCommand, vc.readRemainingContent, vc.readRemainingPadding)
				if vc.readLastCommand == commandPaddingContinue && vc.readRemainingContent == 0 {
					zeroContentFrames++
					if zeroContentFrames > maxZeroContentPaddingFrames {
						return errors.New("XTLS Vision: too many consecutive empty padding frames")
					}
				} else {
					zeroContentFrames = 0
				}
				continue
				//}
			case commandPaddingEnd:
				vc.readProcess.Store(false)
				continue
			case commandPaddingDirect:
				needReturn := false
				if vc.input != nil {
					_, err := buffer.ReadOnceFrom(vc.input)
					if err != nil {
						if !errors.Is(err, io.EOF) {
							return err
						}
					}
					if vc.input.Len() == 0 {
						needReturn = true
						*vc.input = bytes.Reader{} // full reset
						vc.input = nil
					} else { // buffer is full
						return nil
					}
				}
				if vc.rawInput != nil {
					_, err := buffer.ReadOnceFrom(vc.rawInput)
					if err != nil {
						if !errors.Is(err, io.EOF) {
							return err
						}
					}
					needReturn = true
					if vc.rawInput.Len() == 0 {
						*vc.rawInput = bytes.Buffer{} // full reset
						vc.rawInput = nil
					}
				}
				if vc.input == nil && vc.rawInput == nil {
					vc.readProcess.Store(false)
					vc.ExtendedReader = N.NewExtendedReader(vc.netConn)
					vc.readerDirect.Store(true)
					log.Debugln("XTLS Vision direct read start")
				}
				if needReturn {
					return nil
				}
			default:
				err := fmt.Errorf("XTLS Vision read unknown command: %d", vc.readLastCommand)
				log.Debugln("%s", err.Error())
				return err
			}
		}
		return vc.ExtendedReader.ReadBuffer(buffer)
	}
}

func (vc *Conn) Write(p []byte) (int, error) {
	if vc.writeFilterApplicationData.Load() {
		return N.WriteBuffer(vc, buf.As(p))
	}
	return vc.ExtendedWriter.Write(p)
}

func (vc *Conn) WriteBuffer(buffer *buf.Buffer) (err error) {
	if vc.writeFilterApplicationData.Load() {
		if buffer.IsEmpty() {
			ApplyPadding(buffer, commandPaddingContinue, &vc.writeOnceUserUUID, true) // we do a long padding to hide vless header
			return vc.ExtendedWriter.WriteBuffer(buffer)
		}

		vc.FilterTLS(buffer.Bytes())
		buffers := vc.ReshapeBuffer(buffer)
		applyPadding := true
		for i, buffer := range buffers {
			command := commandPaddingContinue
			if applyPadding {
				vc.filterMu.Lock()
				isTLS := vc.isTLS
				isTLS12orAbove := vc.isTLS12orAbove
				enableXTLS := vc.enableXTLS
				packetsToFilter := vc.packetsToFilter
				vc.filterMu.Unlock()

				if isTLS && buffer.Len() > 6 && bytes.Equal(tlsApplicationDataStart, buffer.To(3)) {
					command = commandPaddingEnd
					if enableXTLS {
						command = commandPaddingDirect
					}
					vc.writeFilterApplicationData.Store(false)
					applyPadding = false
				} else if !isTLS12orAbove && packetsToFilter <= 1 {
					command = commandPaddingEnd
					vc.writeFilterApplicationData.Store(false)
					applyPadding = false
				}
				ApplyPadding(buffer, command, &vc.writeOnceUserUUID, isTLS)
			}

			err = vc.ExtendedWriter.WriteBuffer(buffer)
			if err != nil {
				buf.ReleaseMulti(buffers[i:]) // release unwritten buffers
				return
			}
			if command == commandPaddingDirect {
				vc.ExtendedWriter = N.NewExtendedWriter(vc.netConn)
				vc.writeDirect.Store(true)
				vc.writerDirect.Store(true)
				log.Debugln("XTLS Vision direct write start")
				//time.Sleep(5 * time.Millisecond)
			}
		}
		return err
	}
	/*if vc.writeDirect.Load() {
		log.Debugln("XTLS Vision Direct write, payloadLen=%d", buffer.Len())
	}*/
	return vc.ExtendedWriter.WriteBuffer(buffer)
}

func (vc *Conn) FrontHeadroom() int {
	fontHeadroom := PaddingHeaderLen - uuid.Size
	if vc.readFilterUUID.Load() || vc.writeOnceUserUUID != nil {
		fontHeadroom = PaddingHeaderLen
	}
	if vc.writeFilterApplicationData.Load() { // The writer may be replaced, add the required value for vc.netConn
		if abs := N.CalculateFrontHeadroom(vc.netConn) - N.CalculateFrontHeadroom(vc.Conn); abs > 0 {
			fontHeadroom += abs
		}
	}
	return fontHeadroom
}

func (vc *Conn) RearHeadroom() int {
	rearHeadroom := 500 + 900
	if vc.writeFilterApplicationData.Load() { // The writer may be replaced, add the required value for vc.netConn
		if abs := N.CalculateRearHeadroom(vc.netConn) - N.CalculateRearHeadroom(vc.Conn); abs > 0 {
			rearHeadroom += abs
		}
	}
	return rearHeadroom
}

func (vc *Conn) NeedHandshake() bool {
	return vc.writeOnceUserUUID != nil
}

func (vc *Conn) NeedAdditionalReadDeadline() bool {
	return true
}

func (vc *Conn) Upstream() any {
	if vc.writerDirect.Load() || vc.readerDirect.Load() {
		return vc.netConn
	}
	return vc.Conn
}

func (vc *Conn) ReaderPossiblyReplaceable() bool {
	return vc.readProcess.Load()
}

func (vc *Conn) ReaderReplaceable() bool {
	return vc.readerDirect.Load()
}

func (vc *Conn) WriterPossiblyReplaceable() bool {
	return vc.writeFilterApplicationData.Load()
}

func (vc *Conn) WriterReplaceable() bool {
	return vc.writerDirect.Load()
}

func (vc *Conn) Close() error {
	if vc.ReaderReplaceable() || vc.WriterReplaceable() { // ignore send closeNotify alert in tls.Conn
		return vc.netConn.Close()
	}
	return vc.Conn.Close()
}
