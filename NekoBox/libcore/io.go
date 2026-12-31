package libcore

import (
	"archive/zip"
	"fmt"
	"io"
	"libcore/device"
	"os"
	"path/filepath"
	"strings"

	"github.com/sagernet/sing/common"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/ulikunitz/xz"
	"golang.org/x/sys/unix"
)

const (
	// Hard ceilings to mitigate xz/zip decompression bombs while comfortably
	// covering geoip.db, geosite.db, and yacd dashboard assets.
	maxDecompressFileSize int64 = 512 << 20 // 512 MiB per file
	maxUnzipTotalSize     int64 = 512 << 20 // 512 MiB per archive
	maxUnzipEntries             = 4096
)

func Unxz(archive string, path string) (err error) {
	defer device.DeferPanicToError("io.Unxz", func(err_ error) { err = err_ })
	i, err := os.Open(archive)
	if err != nil {
		return err
	}
	defer i.Close()
	r, err := xz.NewReader(i)
	if err != nil {
		return err
	}
	parentDir := filepath.Dir(path)
	if err := os.MkdirAll(parentDir, 0755); err != nil {
		return err
	}
	// WHY: Decompress into a unique sibling temp file and rename atomically
	// so interrupted extractions never leave a truncated geoip.db/geosite.db.
	o, err := os.CreateTemp(parentDir, "."+filepath.Base(path)+".*.tmp")
	if err != nil {
		return err
	}
	tmpPath := o.Name()
	renamed := false
	defer func() {
		if !renamed {
			_ = os.Remove(tmpPath)
		}
	}()
	name := strings.ToLower(filepath.Base(path))
	isGeoAsset := name == geoipDat || name == geositeDat
	limit := maxDecompressFileSize
	if isGeoAsset {
		limit = maxRuleAssetBytes
	}
	n, err := io.Copy(o, io.LimitReader(r, limit+1))
	closeErr := o.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	if n > limit {
		return fmt.Errorf("unxz output exceeds limit (%d bytes)", limit)
	}
	// APK extraction writes directly to the reserved names, bypassing the UI.
	if isGeoAsset {
		if err := ValidateRuleAsset(tmpPath, name); err != nil {
			return err
		}
	}
	if err := os.Chmod(tmpPath, 0o644); err != nil {
		return err
	}
	if err := os.Rename(tmpPath, path); err != nil {
		return err
	}
	renamed = true
	return nil
}

func Unzip(archive string, path string) (err error) {
	defer device.DeferPanicToError("io.Unzip", func(err_ error) { err = err_ })
	r, err := zip.OpenReader(archive)
	if err != nil {
		return err
	}
	defer r.Close()

	if len(r.File) > maxUnzipEntries {
		return fmt.Errorf("zip contains too many entries: %d (max %d)", len(r.File), maxUnzipEntries)
	}

	err = os.MkdirAll(path, 0755)
	if err != nil {
		return err
	}

	destRoot := filepath.Clean(path)
	destClean := destRoot + string(os.PathSeparator)
	var totalWritten int64
	for _, file := range r.File {
		filePath := filepath.Join(path, file.Name)
		cleanFilePath := filepath.Clean(filePath)
		if !strings.HasPrefix(cleanFilePath, destClean) && cleanFilePath != destRoot {
			return fmt.Errorf("illegal file path in zip: %s", file.Name)
		}

		if file.Mode()&os.ModeSymlink != 0 {
			return fmt.Errorf("symlinks are not allowed in zip: %s", file.Name)
		}

		if file.FileInfo().IsDir() {
			err = os.MkdirAll(cleanFilePath, 0755)
			if err != nil {
				return err
			}
			continue
		}

		if err = os.MkdirAll(filepath.Dir(cleanFilePath), 0755); err != nil {
			return err
		}

		newFile, err := os.Create(cleanFilePath)
		if err != nil {
			return err
		}

		zipFile, err := file.Open()
		if err != nil {
			newFile.Close()
			_ = os.Remove(cleanFilePath)
			return err
		}

		remainingTotal := maxUnzipTotalSize - totalWritten
		entryLimit := maxDecompressFileSize
		if remainingTotal < entryLimit {
			entryLimit = remainingTotal
		}
		if entryLimit < 0 {
			entryLimit = 0
		}

		n, copyErr := io.Copy(newFile, io.LimitReader(zipFile, entryLimit+1))
		var errs error
		errs = E.Errors(errs, copyErr)
		errs = E.Errors(errs, common.Close(zipFile, newFile))
		if errs != nil {
			_ = os.Remove(cleanFilePath)
			return errs
		}
		if n > entryLimit {
			_ = os.Remove(cleanFilePath)
			return fmt.Errorf("zip entry %s exceeds decompression size limit", file.Name)
		}
		totalWritten += n
	}

	return nil
}

func resolveAssetsLockPath() string {
	if trimmed := strings.TrimSpace(internalAssetsPath); trimmed != "" {
		return filepath.Join(trimmed, assetsLockFileName)
	}
	if trimmed := strings.TrimSpace(externalAssetsPath); trimmed != "" {
		return filepath.Join(trimmed, assetsLockFileName)
	}
	return ""
}

func flockRetry(fd int, how int) error {
	for {
		err := unix.Flock(fd, how)
		if err != unix.EINTR {
			return err
		}
	}
}

func withAssetsFileLock(fn func() error) error {
	lockPath := resolveAssetsLockPath()
	if lockPath != "" {
		_ = os.MkdirAll(filepath.Dir(lockPath), 0o755)
		if lockFile, err := os.OpenFile(lockPath, os.O_CREATE|os.O_RDWR, 0o600); err == nil {
			defer lockFile.Close()
			if flockErr := flockRetry(int(lockFile.Fd()), unix.LOCK_EX); flockErr == nil {
				defer func() {
					_ = flockRetry(int(lockFile.Fd()), unix.LOCK_UN)
				}()
			}
		}
	}
	return fn()
}

func writeFileAtomic(targetPath string, data []byte, perm os.FileMode) error {
	parentDir := filepath.Dir(targetPath)
	if err := os.MkdirAll(parentDir, 0o755); err != nil {
		return err
	}
	tmpFile, err := os.CreateTemp(parentDir, "."+filepath.Base(targetPath)+".*.tmp")
	if err != nil {
		return err
	}
	tmpPath := tmpFile.Name()
	renamed := false
	defer func() {
		if !renamed {
			_ = os.Remove(tmpPath)
		}
	}()
	if _, err := tmpFile.Write(data); err != nil {
		_ = tmpFile.Close()
		return err
	}
	if err := tmpFile.Chmod(perm); err != nil {
		_ = tmpFile.Close()
		return err
	}
	if err := tmpFile.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmpPath, targetPath); err != nil {
		return err
	}
	renamed = true
	return nil
}

func swapDirectoryAtomic(extractedDir string, dstName string) error {
	if _, statErr := os.Stat(dstName); os.IsNotExist(statErr) {
		return os.Rename(extractedDir, dstName)
	}
	backupStage, err := os.MkdirTemp(filepath.Dir(dstName), "."+filepath.Base(dstName)+".bak-*")
	if err != nil {
		return err
	}
	backupDir := filepath.Join(backupStage, "prev")
	if err := os.Rename(dstName, backupDir); err != nil {
		_ = os.RemoveAll(backupStage)
		return err
	}
	if err := os.Rename(extractedDir, dstName); err != nil {
		_ = os.Rename(backupDir, dstName)
		_ = os.RemoveAll(backupStage)
		return err
	}
	_ = os.RemoveAll(backupStage)
	return nil
}

// extractZipToDirAtomic streams zipReader into a temporary archive inside a staging
// directory under parentDir, extracts into stageDir/out and validates globPattern,
// and atomically swaps the extracted directory onto dstName without deleting dstName beforehand.
func extractZipToDirAtomic(zipReader io.Reader, parentDir string, dstName string, globPattern string) error {
	if err := os.MkdirAll(parentDir, 0o755); err != nil {
		return err
	}
	stageDir, err := os.MkdirTemp(parentDir, "."+filepath.Base(dstName)+".stage-*")
	if err != nil {
		return err
	}
	defer func() {
		_ = os.RemoveAll(stageDir)
	}()

	tmpZipPath := filepath.Join(stageDir, "archive.zip")
	zipFile, err := os.Create(tmpZipPath)
	if err != nil {
		return err
	}
	_, copyErr := io.Copy(zipFile, zipReader)
	closeErr := zipFile.Close()
	if copyErr != nil {
		return copyErr
	}
	if closeErr != nil {
		return closeErr
	}

	outDir := filepath.Join(stageDir, "out")
	if err := os.MkdirAll(outDir, 0o755); err != nil {
		return err
	}
	if err := Unzip(tmpZipPath, outDir); err != nil {
		return err
	}
	_ = os.Remove(tmpZipPath)

	extractedTarget := outDir
	if globPattern != "" {
		matches, err := filepath.Glob(filepath.Join(outDir, globPattern))
		if err != nil {
			return fmt.Errorf("glob %s: %w", globPattern, err)
		}
		if len(matches) != 1 {
			return fmt.Errorf("glob %s found %d result, expect 1", globPattern, len(matches))
		}
		extractedTarget = matches[0]
	}

	return swapDirectoryAtomic(extractedTarget, dstName)
}
