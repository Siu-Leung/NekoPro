package geosite

import (
	"bufio"
	"errors"
	"fmt"
	"io"
	"regexp"
	"sort"
	"strings"
	"unicode/utf8"
)

func validValue(value string) bool {
	return strings.TrimSpace(value) != "" && utf8.ValidString(value) && !strings.ContainsRune(value, 0)
}

// Verify decodes a complete, size-bounded candidate before installation. The
// normal lookup path deliberately reads only the requested category. Here we
// walk payload order once, using the same decoders without caching any rules.
func Verify(input io.ReadSeeker) error {
	r := &Reader{reader: input}
	if err := r.readMetadata(true); err != nil {
		return err
	}
	codes := make([]string, 0, len(r.domainIndex))
	for code := range r.domainIndex {
		codes = append(codes, code)
	}
	sort.Slice(codes, func(i, j int) bool {
		a, b := codes[i], codes[j]
		if r.domainIndex[a] == r.domainIndex[b] {
			// The writer may place empty categories at the next category's offset.
			return r.domainLength[a] < r.domainLength[b]
		}
		return r.domainIndex[a] < r.domainIndex[b]
	})
	if _, err := input.Seek(r.metadataIndex, io.SeekStart); err != nil {
		return err
	}
	counter := &readCounter{Reader: input}
	reader := bufio.NewReader(counter)
	lastOffset, lastCount := -1, -1
	itemsLeft := 10_000_000
	for _, code := range codes {
		offset, count := r.domainIndex[code], r.domainLength[code]
		// Some generators deduplicate identical category payloads. Exact aliases
		// reference an already verified block; never decode it twice.
		if offset == lastOffset && count == lastCount {
			continue
		}
		lastOffset, lastCount = offset, count
		if int64(offset) != counter.count-int64(reader.Buffered()) {
			return fmt.Errorf("invalid geosite offset for %q", code)
		}
		if count > itemsLeft {
			return errors.New("too many geosite items")
		}
		itemsLeft -= count
		for i := range count {
			item, err := readItem(reader, 1<<20)
			if err != nil {
				return fmt.Errorf("read geosite %q[%d]: %w", code, i, err)
			}
			if item.Type > RuleTypeDomainRegex || !validValue(item.Value) {
				return fmt.Errorf("invalid geosite item %q[%d]", code, i)
			}
			if item.Type == RuleTypeDomainRegex {
				if _, err := regexp.Compile(item.Value); err != nil {
					return fmt.Errorf("invalid geosite regex %q[%d]: %w", code, i, err)
				}
			}
		}
	}
	if counter.count == 0 {
		return errors.New("empty geosite payload")
	}
	if _, err := reader.ReadByte(); err != io.EOF {
		if err == nil {
			return errors.New("unexpected trailing geosite data")
		}
		return err
	}
	return nil
}
