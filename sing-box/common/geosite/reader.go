package geosite

import (
	"bufio"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"math"
	"os"
	"sync"
	"sync/atomic"

	E "github.com/sagernet/sing/common/exceptions"
)

// ErrCodeNotFound is returned when a requested category code is absent from the
// parsed geosite metadata index, allowing callers to distinguish missing codes
// from truncated or corrupted database payload reads.
var ErrCodeNotFound = errors.New("geosite code not exists")

type Reader struct {
	access         sync.Mutex
	reader         io.ReadSeeker
	bufferedReader *bufio.Reader
	metadataIndex  int64
	domainIndex    map[string]int
	domainLength   map[string]int
}

func Open(path string) (*Reader, []string, error) {
	content, err := os.Open(path)
	if err != nil {
		return nil, nil, err
	}
	reader, codes, err := NewReader(content)
	if err != nil {
		content.Close()
		return nil, nil, err
	}
	return reader, codes, nil
}

func NewReader(readSeeker io.ReadSeeker) (*Reader, []string, error) {
	reader := &Reader{
		reader: readSeeker,
	}
	err := reader.readMetadata(false)
	if err != nil {
		return nil, nil, err
	}
	codes := make([]string, 0, len(reader.domainIndex))
	for code := range reader.domainIndex {
		codes = append(codes, code)
	}
	return reader, codes, nil
}

func (r *Reader) readMetadata(verify bool) error {
	counter := &readCounter{Reader: r.reader}
	reader := bufio.NewReader(counter)
	version, err := reader.ReadByte()
	if err != nil {
		return err
	}
	if version != 0 {
		return E.New("unknown version")
	}
	entryLength, err := binary.ReadUvarint(reader)
	if err != nil {
		return err
	}
	if verify && (entryLength == 0 || entryLength > 200_000) {
		return E.New("invalid geosite category count")
	}
	domainIndex := make(map[string]int)
	domainLength := make(map[string]int)
	for range entryLength {
		var (
			code       string
			codeIndex  uint64
			codeLength uint64
		)
		if verify {
			code, err = readStringLimited(reader, 1024)
		} else {
			code, err = readString(reader)
		}
		if err != nil {
			return err
		}
		codeIndex, err = binary.ReadUvarint(reader)
		if err != nil {
			return err
		}
		codeLength, err = binary.ReadUvarint(reader)
		if err != nil {
			return err
		}
		if codeIndex > math.MaxInt32 || codeLength > math.MaxInt32 {
			return E.New("invalid metadata entry: ", code)
		}
		if verify {
			if _, duplicate := domainIndex[code]; duplicate || !validValue(code) {
				return E.New("invalid or duplicate geosite category")
			}
		}
		domainIndex[code] = int(codeIndex)
		domainLength[code] = int(codeLength)
	}
	r.domainIndex = domainIndex
	r.domainLength = domainLength
	r.metadataIndex = counter.count - int64(reader.Buffered())
	r.bufferedReader = reader
	return nil
}

func (r *Reader) Read(code string) ([]Item, error) {
	r.access.Lock()
	defer r.access.Unlock()

	index, exists := r.domainIndex[code]
	if !exists {
		return nil, fmt.Errorf("%w: code %s not exists!", ErrCodeNotFound, code)
	}
	_, err := r.reader.Seek(r.metadataIndex+int64(index), io.SeekStart)
	if err != nil {
		return nil, err
	}
	r.bufferedReader.Reset(r.reader)
	length := r.domainLength[code]
	var itemList []Item
	for range length {
		item, err := readItem(r.bufferedReader, math.MaxUint64)
		if err != nil {
			return nil, err
		}
		itemList = append(itemList, item)
	}
	return itemList, nil
}

func (r *Reader) Upstream() any {
	return r.reader
}

type readCounter struct {
	io.Reader
	count int64
}

func (r *readCounter) Read(p []byte) (n int, err error) {
	n, err = r.Reader.Read(p)
	if n > 0 {
		atomic.AddInt64(&r.count, int64(n))
	}
	return
}

func readItem(reader io.ByteReader, limit uint64) (Item, error) {
	t, err := reader.ReadByte()
	if err != nil {
		return Item{}, err
	}
	value, err := readStringLimited(reader, limit)
	return Item{Type: t, Value: value}, err
}

func readString(reader io.ByteReader) (string, error) {
	return readStringLimited(reader, math.MaxUint64)
}

func readStringLimited(reader io.ByteReader, limit uint64) (string, error) {
	length, err := binary.ReadUvarint(reader)
	if err != nil {
		return "", err
	}
	if length > limit {
		return "", E.New("geosite string exceeds limit")
	}
	var result []byte
	for range length {
		var value byte
		value, err = reader.ReadByte()
		if err != nil {
			return "", err
		}
		result = append(result, value)
	}
	return string(result), nil
}
