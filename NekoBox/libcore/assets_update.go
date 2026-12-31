package libcore

import (
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"libcore/device"
)

const (
	// 官方数据源（sing-box 官方发布）
	GeoIPDownloadURL   = "https://github.com/SagerNet/sing-geoip/releases/latest/download/geoip.db"
	GeoSiteDownloadURL = "https://github.com/SagerNet/sing-geosite/releases/latest/download/geosite.db"

	// 最小合法大小：防止下载到错误页/空文件（geoip.db 约 10MB+，保守下限 1MB）
	geoAssetMinSize = 1 << 20

	maxGeoSHA256Bytes = 4 << 10
)

var geoUpdateMu sync.Mutex

// UpdateGeoIP downloads the latest geoip.db from the official source and
// atomically replaces the local asset, then resets the geoip cache so the new
// database takes effect without restarting the process.
//
// Returns a summary string on success, or an error. If the VPN is not connected
// and the source is unreachable, the caller should retry after connecting.
func UpdateGeoIP() (string, error) {
	return UpdateGeoIPWithProxy(0)
}

func UpdateGeoIPWithProxy(socksPort int32) (summary string, err error) {
	defer device.DeferPanicToError("UpdateGeoIPWithProxy", func(panicErr error) {
		summary = ""
		err = panicErr
	})
	return downloadGeoAsset(geoipDat, GeoIPDownloadURL, socksPort, geoAssetMinSize, validateGeoIPFile, func() {
		ResetGeoipCache()
	})
}

// UpdateGeoSite downloads the latest geosite.db from the official source and
// atomically replaces the local asset, then resets the geosite cache.
func UpdateGeoSite() (string, error) {
	return UpdateGeoSiteWithProxy(0)
}

func UpdateGeoSiteWithProxy(socksPort int32) (summary string, err error) {
	defer device.DeferPanicToError("UpdateGeoSiteWithProxy", func(panicErr error) {
		summary = ""
		err = panicErr
	})
	return downloadGeoAsset(geositeDat, GeoSiteDownloadURL, socksPort, geoAssetMinSize, validateGeoSiteFile, func() {
		ResetGeositeCache()
	})
}

func validateGeoIPFile(path string) error {
	return ValidateRuleAsset(path, geoipDat)
}

func validateGeoSiteFile(path string) error {
	return ValidateRuleAsset(path, geositeDat)
}

func versionFileForGeoAsset(fileName string) string {
	switch fileName {
	case geoipDat:
		return geoipVersion
	case geositeDat:
		return geositeVersion
	default:
		ext := filepath.Ext(fileName)
		base := strings.TrimSuffix(fileName, ext)
		if base == "" {
			return ""
		}
		return base + ".version.txt"
	}
}

// resolveDownloadedGeoVersionMarker derives a chronological version marker for
// GitHub release downloads so official updates do not permanently lock out
// future APK-bundled upgrades behind "Custom", while preserving "Custom" for
// non-GitHub custom mirrors.
func resolveDownloadedGeoVersionMarker(rawURL, finalURL string, now time.Time) string {
	extractFromGitHub := func(candidate string) (string, bool) {
		u, err := url.Parse(strings.TrimSpace(candidate))
		if err != nil || u == nil || !strings.EqualFold(u.Scheme, "https") || !strings.EqualFold(u.Hostname(), "github.com") {
			return "", false
		}
		parts := strings.Split(strings.Trim(u.Path, "/"), "/")
		// /<owner>/<repo>/releases/download/<tag>/<file>
		if len(parts) >= 6 && parts[2] == "releases" && parts[3] == "download" {
			tag := strings.TrimSpace(parts[4])
			if tag == "" || tag == "." || tag == ".." {
				return "", false
			}
			if strings.EqualFold(tag, "latest") {
				return now.UTC().Format("20060102150405"), true
			}
			return tag, true
		}
		// /<owner>/<repo>/releases/latest/download/<file>
		if len(parts) >= 6 && parts[2] == "releases" && parts[3] == "latest" && parts[4] == "download" {
			return now.UTC().Format("20060102150405"), true
		}
		return "", false
	}
	if tag, ok := extractFromGitHub(finalURL); ok {
		return tag
	}
	if tag, ok := extractFromGitHub(rawURL); ok {
		return tag
	}
	return customAssetVersionMarker
}

func parseSHA256Digest(raw string) ([]byte, error) {
	fields := strings.Fields(strings.TrimSpace(raw))
	if len(fields) == 0 {
		return nil, errors.New("empty sha256sum response")
	}
	token := strings.TrimSpace(fields[0])
	if len(token) != sha256.Size*2 {
		return nil, fmt.Errorf("invalid sha256sum digest length %d", len(token))
	}
	digest, err := hex.DecodeString(token)
	if err != nil || len(digest) != sha256.Size {
		return nil, fmt.Errorf("invalid sha256sum hex digest: %w", err)
	}
	return digest, nil
}

func computeFileSHA256(path string) ([]byte, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return nil, err
	}
	return h.Sum(nil), nil
}

func fetchOptionalGeoSHA256(client HTTPClient, assetURL string) ([]byte, bool, error) {
	req := client.NewRequest()
	if err := req.SetURL(assetURL + ".sha256sum"); err != nil {
		return nil, false, nil
	}
	resp, err := req.Execute()
	if err != nil {
		var statusErr *httpStatusError
		if errors.As(err, &statusErr) && statusErr.StatusCode == http.StatusNotFound {
			// Checksum sidecar explicitly absent on mirror; fall back to structural DB verification.
			return nil, false, nil
		}
		return nil, true, fmt.Errorf("fetch sha256sum: %w", err)
	}
	raw, err := resp.GetContentWithLimit(maxGeoSHA256Bytes)
	if err != nil {
		return nil, true, fmt.Errorf("read sha256sum: %w", err)
	}
	digest, err := parseSHA256Digest(string(raw))
	if err != nil {
		return nil, true, err
	}
	return digest, true, nil
}

func downloadGeoAsset(fileName, assetURL string, socksPort int32, minSize int64, validate func(string) error, onSuccess func()) (string, error) {
	geoUpdateMu.Lock()
	EnsureAssetsReady()
	defer geoUpdateMu.Unlock()

	if strings.TrimSpace(externalAssetsPath) == "" {
		return "", errors.New("external assets path is not configured")
	}
	dst := filepath.Join(externalAssetsPath, fileName)
	if err := os.MkdirAll(externalAssetsPath, 0o755); err != nil {
		return "", err
	}

	tmpFile, err := os.CreateTemp(externalAssetsPath, "."+fileName+".*.tmp")
	if err != nil {
		return "", fmt.Errorf("create temp for %s: %w", fileName, err)
	}
	tmp := tmpFile.Name()
	_ = tmpFile.Close()
	renamed := false
	defer func() {
		if !renamed {
			_ = os.Remove(tmp)
		}
	}()

	client := NewHttpClient()
	client.KeepAlive()
	if socksPort > 0 && socksPort <= 65535 {
		client.ForceSocks5(socksPort)
	}
	defer client.Close()

	request := client.NewRequest()
	if err := request.SetURL(assetURL); err != nil {
		return "", err
	}
	response, err := request.Execute()
	if err != nil {
		return "", fmt.Errorf("download %s: %w", fileName, err)
	}
	var finalURL string
	if sb := response.GetFinalURL(); sb != nil {
		finalURL = sb.Value
	}
	if err := response.WriteToWithLimit(tmp, maxRuleAssetBytes); err != nil {
		return "", fmt.Errorf("save %s: %w", fileName, err)
	}
	stat, err := os.Stat(tmp)
	if err != nil {
		return "", fmt.Errorf("stat %s: %w", fileName, err)
	}
	if minSize > 0 && stat.Size() < minSize {
		return "", fmt.Errorf("downloaded %s too small: %d bytes", fileName, stat.Size())
	}

	if expectedSum, hasChecksum, sumErr := fetchOptionalGeoSHA256(client, assetURL); hasChecksum {
		if sumErr != nil {
			return "", fmt.Errorf("verify %s sha256sum: %w", fileName, sumErr)
		}
		actualSum, hashErr := computeFileSHA256(tmp)
		if hashErr != nil {
			return "", fmt.Errorf("hash %s: %w", fileName, hashErr)
		}
		if subtle.ConstantTimeCompare(actualSum, expectedSum) != 1 {
			return "", fmt.Errorf("%s sha256 checksum mismatch", fileName)
		}
	}

	if validate != nil {
		if err := validate(tmp); err != nil {
			return "", err
		}
	}

	now := time.Now()
	versionMarker := resolveDownloadedGeoVersionMarker(assetURL, finalURL, now)
	if err := withAssetsFileLock(func() error {
		if err := os.Rename(tmp, dst); err != nil {
			return fmt.Errorf("replace %s: %w", fileName, err)
		}
		renamed = true
		if versionFile := versionFileForGeoAsset(fileName); versionFile != "" {
			versionPath := filepath.Join(externalAssetsPath, versionFile)
			if err := writeFileAtomic(versionPath, []byte(versionMarker), 0o644); err != nil {
				return fmt.Errorf("update %s: %w", versionFile, err)
			}
		}
		return nil
	}); err != nil {
		return "", err
	}

	if onSuccess != nil {
		onSuccess()
	}
	return fmt.Sprintf("%s:%s:%d", fileName, now.Format("200601021504"), stat.Size()), nil
}
