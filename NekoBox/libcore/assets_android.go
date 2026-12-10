//go:build android

package libcore

import (
	"fmt"
	"io"
	"log"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"golang.org/x/mobile/asset"
	"golang.org/x/sys/unix"
)

func extractAssets() {
	if lockPath := resolveAssetsLockPath(); lockPath != "" {
		_ = os.MkdirAll(filepath.Dir(lockPath), 0o755)
		// WHY: Serialize asset extraction across Android main and :bg processes so
		// concurrent startups never clobber geoip.db, geosite.db, yacd, or metacubexd.
		if lockFile, err := os.OpenFile(lockPath, os.O_CREATE|os.O_RDWR, 0o600); err == nil {
			defer lockFile.Close()
			if flockErr := flockRetry(int(lockFile.Fd()), unix.LOCK_EX); flockErr == nil {
				defer func() {
					_ = flockRetry(int(lockFile.Fd()), unix.LOCK_UN)
				}()
			} else {
				log.Println("WARN: flock assets lock failed:", flockErr)
			}
		} else {
			log.Println("WARN: open assets lock failed:", err)
		}
	}

	useOfficialAssets := intfNB4A != nil && intfNB4A.UseOfficialAssets()

	extract := func(name string) {
		err := extractAssetName(name, useOfficialAssets)
		if err != nil {
			log.Println("Extract", name, "failed:", err)
		}
	}

	extract(geoipDat)
	extract(geositeDat)
	extract(yacdDstFolder)
	extract(metacubexdDstFolder)
}

// 这里解压的是 apk 里面的
func extractAssetName(name string, useOfficialAssets bool) error {
	// 支持非官方源的，就是 replaceable，放 Android 目录
	// 不支持非官方源的，就放 file 目录
	replaceable := true

	var version string
	var apkPrefix string
	switch name {
	case geoipDat:
		version = geoipVersion
		apkPrefix = apkAssetPrefixSingBox
	case geositeDat:
		version = geositeVersion
		apkPrefix = apkAssetPrefixSingBox
	case yacdDstFolder:
		version = yacdVersion
		replaceable = false
	case metacubexdDstFolder:
		version = metacubexdVersion
		replaceable = false
	}

	var dir string
	if !replaceable {
		dir = internalAssetsPath
	} else {
		dir = externalAssetsPath
	}
	dstName := filepath.Join(dir, name)
	versionPath := filepath.Join(dir, version)

	var localVersion string
	var assetVersion string

	// loadAssetVersion from APK
	loadAssetVersion := func() error {
		av, err := asset.Open(apkPrefix + version)
		if err != nil {
			return fmt.Errorf("open version in assets: %v", err)
		}
		b, err := io.ReadAll(av)
		av.Close()
		if err != nil {
			return fmt.Errorf("read internal version: %v", err)
		}
		assetVersion = string(b)
		return nil
	}
	if err := loadAssetVersion(); err != nil {
		return err
	}

	var doExtract bool

	if _, err := os.Stat(dstName); err != nil {
		// assetFileMissing
		doExtract = true
	} else if useOfficialAssets || !replaceable {
		// 官方源升级
		b, err := os.ReadFile(versionPath)
		if err != nil {
			// versionFileMissing
			doExtract = true
			_ = os.RemoveAll(versionPath)
		} else {
			localVersion = strings.TrimSpace(string(b))
			trimmedAssetVersion := strings.TrimSpace(assetVersion)
			if localVersion == customAssetVersionMarker {
				doExtract = false
			} else {
				av, err := strconv.ParseUint(trimmedAssetVersion, 10, 64)
				if err != nil {
					doExtract = trimmedAssetVersion != localVersion
				} else {
					lv, err := strconv.ParseUint(localVersion, 10, 64)
					doExtract = err != nil || av > lv
				}
			}
		}
	} else {
		//非官方源不升级
	}

	if !doExtract {
		return nil
	}

	extractXz := func(f asset.File) error {
		if err := os.MkdirAll(filepath.Dir(dstName), 0o755); err != nil {
			_ = f.Close()
			return fmt.Errorf("extract xz: %v", err)
		}
		tmpFile, err := os.CreateTemp(filepath.Dir(dstName), "."+filepath.Base(dstName)+".*.xz")
		if err != nil {
			_ = f.Close()
			return fmt.Errorf("extract xz: %v", err)
		}
		tmpXzName := tmpFile.Name()
		_ = tmpFile.Close()
		defer os.Remove(tmpXzName)

		err = extractAsset(f, tmpXzName)
		if err == nil {
			err = Unxz(tmpXzName, dstName)
		}
		if err != nil {
			return fmt.Errorf("extract xz: %v", err)
		}
		return nil
	}

	extractZipFolder := func(zipAssetName string, globPattern string) error {
		f, err := asset.Open(zipAssetName)
		if err != nil {
			return fmt.Errorf("open %s in assets: %w", zipAssetName, err)
		}
		defer f.Close()
		if err := extractZipToDirAtomic(f, internalAssetsPath, dstName, globPattern); err != nil {
			return fmt.Errorf("extract zip %s: %w", zipAssetName, err)
		}
		if stale, globErr := filepath.Glob(filepath.Join(internalAssetsPath, globPattern)); globErr == nil {
			for _, stalePath := range stale {
				if filepath.Clean(stalePath) != filepath.Clean(dstName) {
					_ = os.RemoveAll(stalePath)
				}
			}
		}
		return nil
	}

	switch name {
	case yacdDstFolder:
		if err := extractZipFolder("yacd.zip", "Yacd-*"); err != nil {
			log.Println("extractZipFolder yacd error:", err)
			return err
		}
	case metacubexdDstFolder:
		if err := extractZipFolder("metacubexd.zip", "MetaCubeXD-*"); err != nil {
			log.Println("extractZipFolder metacubexd error:", err)
			return err
		}
	default:
		f, err := asset.Open(apkPrefix + name + ".xz")
		if err != nil {
			return fmt.Errorf("open %s.xz in assets: %w", name, err)
		}
		if err := extractXz(f); err != nil {
			log.Println("extractXz error:", err)
			return err
		}
	}

	if err := writeFileAtomic(versionPath, []byte(assetVersion), 0o644); err != nil {
		return fmt.Errorf("create version: %v", err)
	}
	return nil
}

func extractAsset(i asset.File, path string) error {
	defer i.Close()
	o, err := os.Create(path)
	if err != nil {
		return err
	}
	_, copyErr := io.Copy(o, i)
	closeErr := o.Close()
	if copyErr != nil {
		return copyErr
	}
	if closeErr != nil {
		return closeErr
	}
	log.Println("Extract >>", path)
	return nil
}
