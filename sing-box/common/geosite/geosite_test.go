package geosite_test

import (
	"bytes"
	"errors"
	"io"
	"testing"

	"github.com/sagernet/sing-box/common/geosite"

	"github.com/stretchr/testify/require"
)

func TestGeosite(t *testing.T) {
	t.Parallel()

	var buffer bytes.Buffer
	err := geosite.Write(&buffer, map[string][]geosite.Item{
		"test": {
			{
				Type:  geosite.RuleTypeDomain,
				Value: "example.org",
			},
		},
	})
	require.NoError(t, err)
	reader, codes, err := geosite.NewReader(bytes.NewReader(buffer.Bytes()))
	require.NoError(t, err)
	require.Equal(t, []string{"test"}, codes)
	items, err := reader.Read("test")
	require.NoError(t, err)
	require.Equal(t, []geosite.Item{{
		Type:  geosite.RuleTypeDomain,
		Value: "example.org",
	}}, items)

	_, missingErr := reader.Read("not-in-index")
	require.Error(t, missingErr)
	require.True(t, errors.Is(missingErr, geosite.ErrCodeNotFound))

	// Truncate the payload section while keeping the header metadata intact:
	// reading an indexed category must return an I/O/EOF error NOT matching ErrCodeNotFound.
	raw := buffer.Bytes()
	truncated := raw[:len(raw)-5]
	truncReader, truncCodes, err := geosite.NewReader(bytes.NewReader(truncated))
	require.NoError(t, err)
	require.Equal(t, []string{"test"}, truncCodes)
	_, corruptErr := truncReader.Read("test")
	require.Error(t, corruptErr)
	require.False(t, errors.Is(corruptErr, geosite.ErrCodeNotFound))
	require.True(t, errors.Is(corruptErr, io.EOF) || errors.Is(corruptErr, io.ErrUnexpectedEOF))
}
