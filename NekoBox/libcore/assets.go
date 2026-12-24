package libcore

import (
	"libcore/device"
	"log"
	"strconv"
	"strings"
	"sync"
)

const (
	geoipDat       = "geoip.db"
	geositeDat     = "geosite.db"
	geoipVersion   = "geoip.version.txt"
	geositeVersion = "geosite.version.txt"

	yacdDstFolder       = "yacd"
	yacdVersion         = "yacd.version.txt"
	metacubexdDstFolder = "metacubexd"
	metacubexdVersion   = "metacubexd.version.txt"

	assetsLockFileName       = ".assets.lock"
	customAssetVersionMarker = "Custom"
)

var apkAssetPrefixSingBox = "sing-box/"
var internalAssetsPath string
var externalAssetsPath string

var (
	assetsExtractMu sync.Mutex
	assetsReadyCh   chan struct{}
)

func launchAsyncExtractAssets() {
	done := make(chan struct{})
	assetsExtractMu.Lock()
	prev := assetsReadyCh
	assetsReadyCh = done
	assetsExtractMu.Unlock()
	go func() {
		defer close(done)
		defer device.DeferPanicToError("extractAssets", func(err error) { log.Println(err) })
		if prev != nil {
			<-prev
		}
		extractAssets()
	}()
}

// EnsureAssetsReady waits for any background APK asset extraction started by
// InitCore to complete. Returns immediately when no extraction is pending.
func EnsureAssetsReady() {
	assetsExtractMu.Lock()
	ch := assetsReadyCh
	assetsExtractMu.Unlock()
	if ch != nil {
		<-ch
	}
}

func parseNormalizedDateStampVersion(raw string) (uint64, bool) {
	if len(raw) < 8 || len(raw) > 14 || !strings.HasPrefix(raw, "20") {
		return 0, false
	}
	for i := 0; i < len(raw); i++ {
		if raw[i] < '0' || raw[i] > '9' {
			return 0, false
		}
	}
	padded := raw + strings.Repeat("0", 14-len(raw))
	val, err := strconv.ParseUint(padded, 10, 64)
	if err != nil {
		return 0, false
	}
	return val, true
}

// isApkAssetVersionNewer reports whether the APK-bundled asset version should
// replace the installed local asset version. Date-stamped geo versions (8-digit
// YYYYMMDD vs 12/14-digit YYYYMMDDHHMM[SS]) are compared on a normalized 14-digit
// timeline so mixed tag granularities never invert chronological order.
func isApkAssetVersionNewer(apkVersion, localVersion string) bool {
	trimmedApk := strings.TrimSpace(apkVersion)
	trimmedLocal := strings.TrimSpace(localVersion)
	if trimmedLocal == customAssetVersionMarker {
		return false
	}
	if trimmedLocal == "" {
		return true
	}
	if apkStamp, okA := parseNormalizedDateStampVersion(trimmedApk); okA {
		if locStamp, okL := parseNormalizedDateStampVersion(trimmedLocal); okL {
			return apkStamp > locStamp
		}
	}
	av, err := strconv.ParseUint(trimmedApk, 10, 64)
	if err != nil {
		return trimmedApk != trimmedLocal
	}
	lv, err := strconv.ParseUint(trimmedLocal, 10, 64)
	return err != nil || av > lv
}
