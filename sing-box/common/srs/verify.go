package srs

import (
	"bufio"
	"compress/zlib"
	"encoding/binary"
	"errors"
	"fmt"
	"io"

	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/varbin"
)

// Bound expansion of logical groups, string lists and range tables separately
// from the decompressed byte stream. Only staged imports use these budgets.
type verificationReader struct {
	*bufio.Reader
	rulesLeft uint64
	itemsLeft uint64
}

func reserveItems(reader varbin.Reader, n uint64) error {
	if r, ok := reader.(*verificationReader); ok {
		if n > r.itemsLeft {
			return errors.New("too many rule-set items")
		}
		r.itemsLeft -= n
	}
	return nil
}

// Verify uses the runtime decoder one rule at a time. Reading through both EOFs
// also checks the zlib checksum and rejects unconsumed or appended data.
func Verify(input io.Reader, maxDecoded int64, check func(option.HeadlessRule) error) error {
	raw := bufio.NewReader(input)
	version, err := readVersion(raw)
	if err != nil {
		return err
	}
	if _, err := (option.PlainRuleSetCompat{Version: version}).Upgrade(); err != nil {
		return err
	}
	zr, err := zlib.NewReader(raw)
	if err != nil {
		return err
	}
	defer zr.Close()
	limited := &io.LimitedReader{R: zr, N: maxDecoded + 1}
	reader := &verificationReader{bufio.NewReader(limited), 100_000, 2_000_000}
	count, err := binary.ReadUvarint(reader)
	if err != nil {
		return err
	}
	for i := range count {
		rule, err := readRule(reader, false, 0)
		if err != nil {
			return fmt.Errorf("read rule[%d]: %w", i, err)
		}
		if err := check(rule); err != nil {
			return fmt.Errorf("validate rule[%d]: %w", i, err)
		}
	}
	if limited.N == 0 {
		return errors.New("rule-set exceeds decoded size limit")
	}
	for _, stream := range []io.ByteReader{reader, raw} {
		if _, err := stream.ReadByte(); err != io.EOF {
			if err == nil {
				return errors.New("unexpected trailing rule-set data")
			}
			return err
		}
	}
	return nil
}
