package libcore

import (
	"context"
	"errors"
	"fmt"
	"os"
	"strings"
	"unicode/utf8"

	"github.com/oschwald/maxminddb-golang"
	"github.com/sagernet/sing-box/common/geosite"
	"github.com/sagernet/sing-box/common/srs"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/route/rule"
)

const maxRuleAssetBytes = 64 << 20

// ValidateRuleAsset examines only the staged candidate. The actual destination
// (not the randomized temp filename) determines which decoder must accept it.
// Never register readers or update the live caches during a validation pass.
func ValidateRuleAsset(path, destination string) (err error) {
	defer func() {
		if recover() != nil {
			err = errors.New("failed to decode rule asset")
		}
		if err != nil {
			err = fmt.Errorf("invalid %s: %w", destination, err)
		}
	}()
	f, err := os.Open(path)
	if err != nil {
		return err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return err
	}
	if !info.Mode().IsRegular() || info.Size() <= 0 || info.Size() > maxRuleAssetBytes {
		return errors.New("rule asset must be a nonempty file up to 64 MiB")
	}
	switch strings.ToLower(destination) {
	case geoipDat:
		return verifyMMDB(path, true)
	case geositeDat:
		return geosite.Verify(f)
	}

	// Custom .db files may hold a binary rule-set or a standalone DB. SQLite
	// is handled separately by the Android read-only database implementation.
	var prefix [3]byte
	if _, err := f.ReadAt(prefix[:], 0); err != nil {
		return err
	}
	if prefix == srs.MagicBytes {
		return srs.Verify(f, maxRuleAssetBytes, func(options option.HeadlessRule) error {
			_, err := rule.NewHeadlessRule(context.Background(), options)
			return err
		})
	}
	// A valid MMDB may also begin with a zero byte. Never use that byte alone
	// to decide which decoder owns a custom asset.
	if prefix[0] == 0 && geosite.Verify(f) == nil {
		return nil
	}
	return verifyMMDB(path, false)
}

func verifyMMDB(path string, geoIP bool) error {
	r, err := maxminddb.Open(path)
	if err != nil {
		return err
	}
	defer r.Close()
	// Official sing-geoip ships an empty description map. MaxMind Verify
	// insists on this display-only field. Supply it on this private reader,
	// not on disk, so schema, tree, offsets and data still get verified.
	// Mirrors may use other type labels: require a nonempty type and verify
	// the actual country-code schema below rather than matching one label.
	if r.Metadata.DatabaseType != "" && len(r.Metadata.Description) == 0 {
		r.Metadata.Description = map[string]string{"en": r.Metadata.DatabaseType}
	}

	// Check the same value type as loadGeoIPRules, not just MMDB structure:
	// generic city/ASN maps are not valid country-code strings. Bound the
	// full traversal (including aliases) before running the library verifier.
	networks := r.Networks()
	count := 0
	for networks.Next() {
		count++
		if count > 8_000_000 {
			return errors.New("too many MMDB networks")
		}
		if geoIP {
			var code string
			if _, err := networks.Network(&code); err != nil {
				return err
			}
			if code == "" || !utf8.ValidString(code) || strings.ContainsRune(code, 0) ||
				code != strings.ToLower(strings.TrimSpace(code)) {
				return errors.New("invalid GeoIP category")
			}
		}
	}
	if err := networks.Err(); err != nil {
		return err
	}
	if count == 0 {
		return errors.New("empty MMDB")
	}
	return r.Verify()
}
