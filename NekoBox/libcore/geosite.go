package libcore

import (
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"sync"

	geosites "github.com/sagernet/sing-box/common/geosite"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/nekoutils"
	"github.com/sagernet/sing-box/option"
)

var (
	geositeMu           sync.RWMutex
	cachedGeositeReader *geosites.Reader
	cachedGeositePath   string
	cachedGeositeInfo   os.FileInfo
)

// geositeLegacyAliases maps exact 1:1 Loyalsoldier category names to their
// canonical SagerNet sing-geosite attribute codes when the literal code is
// absent from the installed geosite.db.
var geositeLegacyAliases = map[string]string{
	"apple-cn":          "apple@cn",
	"google-cn":         "google@cn",
	"steam-cn":          "steam@cn",
	"category-games-cn": "category-games@cn",
}

func closeGeositeReader(r *geosites.Reader) {
	if r == nil {
		return
	}
	if closer, ok := r.Upstream().(io.Closer); ok {
		_ = closer.Close()
	}
}

func readGeoSiteCode(path, code string) (items []geosites.Item, openErr error, readErr error) {
	currentInfo, statErr := os.Stat(path)
	if statErr != nil {
		return nil, statErr, nil
	}

	geositeMu.RLock()
	if cachedGeositeReader != nil && cachedGeositePath == path && sameGeoFile(cachedGeositeInfo, currentInfo) {
		items, readErr = cachedGeositeReader.Read(code)
		geositeMu.RUnlock()
		return items, nil, readErr
	}
	geositeMu.RUnlock()

	geositeMu.Lock()
	defer geositeMu.Unlock()
	if latestInfo, err := os.Stat(path); err == nil {
		currentInfo = latestInfo
	}
	if cachedGeositeReader == nil || cachedGeositePath != path || !sameGeoFile(cachedGeositeInfo, currentInfo) {
		r, _, err := geosites.Open(path)
		if err != nil {
			return nil, err, nil
		}
		closeGeositeReader(cachedGeositeReader)
		cachedGeositeReader = r
		cachedGeositePath = path
		cachedGeositeInfo = currentInfo
	}
	items, readErr = cachedGeositeReader.Read(code)
	return items, nil, readErr
}

// ResetGeositeCache closes and drops the cached geosite reader so that a newly
// updated geosite.db takes effect without restarting the process.
func ResetGeositeCache() {
	geositeMu.Lock()
	defer geositeMu.Unlock()
	closeGeositeReader(cachedGeositeReader)
	cachedGeositeReader = nil
	cachedGeositePath = ""
	cachedGeositeInfo = nil
}

func getGeoSiteRules(code string) ([]option.HeadlessRule, error) {
	dbPath := filepath.Join(externalAssetsPath, geositeDat)
	normalized := strings.ToLower(strings.TrimSpace(code))
	lookupCode := normalized
	if lookupCode == "" {
		lookupCode = code
	}
	sourceSet, openErr, readErr := readGeoSiteCode(dbPath, lookupCode)
	if openErr != nil {
		return nil, openErr
	}
	if readErr != nil {
		if alias, ok := geositeLegacyAliases[normalized]; ok {
			aliasSet, aliasOpenErr, aliasReadErr := readGeoSiteCode(dbPath, alias)
			if aliasOpenErr != nil {
				return nil, aliasOpenErr
			}
			if aliasReadErr == nil {
				sourceSet = aliasSet
				readErr = nil
			}
		}
	}
	if readErr != nil {
		return nil, fmt.Errorf("%w: geosite code %q not found: %w", nekoutils.ErrGeoCodeNotFound, code, readErr)
	}

	var headlessRule option.DefaultHeadlessRule
	defaultRule := geosites.Compile(sourceSet)
	headlessRule.Domain = defaultRule.Domain
	headlessRule.DomainSuffix = defaultRule.DomainSuffix
	headlessRule.DomainKeyword = defaultRule.DomainKeyword
	headlessRule.DomainRegex = defaultRule.DomainRegex

	return []option.HeadlessRule{
		{
			Type:           C.RuleTypeDefault,
			DefaultOptions: headlessRule,
		},
	}, nil
}

func init() {
	nekoutils.GetGeoSiteHeadlessRules = getGeoSiteRules
}
