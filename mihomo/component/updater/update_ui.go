package updater

import (
	"archive/tar"
	"archive/zip"
	"bytes"
	"compress/gzip"
	"errors"
	"fmt"
	"io"
	"net/netip"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"strings"
	"sync"
	"syscall"

	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/log"
)

type UIUpdater struct {
	externalUIURL  string
	externalUIPath string
	autoDownloadUI bool

	mutex sync.Mutex
}

type compressionType int

const (
	typeUnknown compressionType = iota
	typeZip
	typeTarGzip
)

func (t compressionType) String() string {
	switch t {
	case typeZip:
		return "zip"
	case typeTarGzip:
		return "tar.gz"
	default:
		return "unknown"
	}
}

var DefaultUiUpdater = &UIUpdater{}

func NewUiUpdater(externalUI, externalUIURL, externalUIName string) *UIUpdater {
	updater := &UIUpdater{}
	// checkout externalUI exist
	if externalUI != "" {
		updater.autoDownloadUI = true
		updater.externalUIPath = C.Path.Resolve(externalUI)
	} else {
		// default externalUI path
		updater.externalUIPath = path.Join(C.Path.HomeDir(), "ui")
	}

	// checkout UIpath/name exist
	if externalUIName != "" {
		updater.autoDownloadUI = true
		updater.externalUIPath = path.Join(updater.externalUIPath, externalUIName)
	}

	if externalUIURL != "" {
		updater.externalUIURL = externalUIURL
	}
	return updater
}

func (u *UIUpdater) AutoDownloadUI() {
	u.mutex.Lock()
	defer u.mutex.Unlock()
	if u.autoDownloadUI {
		dirEntries, _ := os.ReadDir(u.externalUIPath)
		if len(dirEntries) > 0 {
			log.Infoln("UI already exists, skip downloading")
		} else {
			log.Infoln("External UI downloading ...")
			err := u.downloadUI()
			if err != nil {
				log.Errorln("Error downloading UI: %s", err)
			}
		}
	}
}

func (u *UIUpdater) DownloadUI() error {
	u.mutex.Lock()
	defer u.mutex.Unlock()
	return u.downloadUI()
}

func detectFileType(data []byte) compressionType {
	if len(data) < 4 {
		return typeUnknown
	}

	// Zip: 0x50 0x4B 0x03 0x04
	if data[0] == 0x50 && data[1] == 0x4B && data[2] == 0x03 && data[3] == 0x04 {
		return typeZip
	}

	// GZip: 0x1F 0x8B
	if data[0] == 0x1F && data[1] == 0x8B {
		return typeTarGzip
	}

	return typeUnknown
}

var (
	externalUICGNAT           = netip.MustParsePrefix("100.64.0.0/10")
	externalUIIETFProtocol4   = netip.MustParsePrefix("192.0.0.0/24")
	externalUIBenchmarkFakeIP = netip.MustParsePrefix("198.18.0.0/15")
	externalUINAT64WellKnown  = netip.MustParsePrefix("64:ff9b::/96")
	externalUINAT64LocalUse   = netip.MustParsePrefix("64:ff9b:1::/48")
	externalUISixToFour       = netip.MustParsePrefix("2002::/16")
	externalUIIPv4Compatible  = netip.MustParsePrefix("::/96")
	externalUIIPv4Translated  = netip.MustParsePrefix("::ffff:0:0:0/96")
	externalUISiteLocal       = netip.MustParsePrefix("fec0::/10")
	externalUIDiscardOnly     = netip.MustParsePrefix("100::/64")
	externalUITeredo          = netip.MustParsePrefix("2001::/32")
	externalUIBenchmarking6   = netip.MustParsePrefix("2001:2::/48")
	externalUIOrchidV1        = netip.MustParsePrefix("2001:10::/28")
	externalUIOrchidV2        = netip.MustParsePrefix("2001:20::/28")
	externalUIDocumentation6  = netip.MustParsePrefix("2001:db8::/32")
	externalUIDoc6New         = netip.MustParsePrefix("3fff::/20")
)

func isPublicExternalUIIP(addr netip.Addr) bool {
	if !addr.IsValid() || addr.Zone() != "" {
		return false
	}
	addr = addr.Unmap()
	if addr.IsLoopback() || addr.IsPrivate() || addr.IsLinkLocalUnicast() ||
		addr.IsLinkLocalMulticast() || addr.IsInterfaceLocalMulticast() ||
		addr.IsMulticast() || addr.IsUnspecified() || !addr.IsGlobalUnicast() {
		return false
	}
	if addr.Is4() {
		b := addr.As4()
		if b[0] == 0 || b[0] >= 224 {
			return false
		}
		return !externalUICGNAT.Contains(addr) &&
			!externalUIIETFProtocol4.Contains(addr) &&
			!externalUIBenchmarkFakeIP.Contains(addr)
	}
	if externalUIIPv4Compatible.Contains(addr) || externalUIIPv4Translated.Contains(addr) {
		return false
	}
	if externalUINAT64WellKnown.Contains(addr) {
		b := addr.As16()
		return isPublicExternalUIIP(netip.AddrFrom4([4]byte{b[12], b[13], b[14], b[15]}))
	}
	if externalUISixToFour.Contains(addr) {
		b := addr.As16()
		return isPublicExternalUIIP(netip.AddrFrom4([4]byte{b[2], b[3], b[4], b[5]}))
	}
	if externalUINAT64LocalUse.Contains(addr) || externalUISiteLocal.Contains(addr) ||
		externalUIDiscardOnly.Contains(addr) || externalUITeredo.Contains(addr) ||
		externalUIBenchmarking6.Contains(addr) || externalUIOrchidV1.Contains(addr) ||
		externalUIOrchidV2.Contains(addr) || externalUIDocumentation6.Contains(addr) ||
		externalUIDoc6New.Contains(addr) {
		return false
	}
	return true
}

func validateExternalUIURL(rawURL string) error {
	u, err := url.Parse(strings.TrimSpace(rawURL))
	if err != nil || u == nil {
		return fmt.Errorf("invalid external UI URL")
	}
	if !strings.EqualFold(u.Scheme, "https") {
		return fmt.Errorf("external UI URL must use https")
	}
	if u.User != nil {
		return fmt.Errorf("external UI URL must not contain user credentials")
	}
	host := strings.ToLower(strings.TrimSuffix(u.Hostname(), "."))
	if host == "" || strings.Contains(host, "%") || host == "localhost" || strings.HasSuffix(host, ".localhost") || strings.HasSuffix(host, ".local") {
		return fmt.Errorf("external UI URL host is not allowed")
	}
	if ip, parseErr := netip.ParseAddr(host); parseErr == nil {
		if !isPublicExternalUIIP(ip) {
			return fmt.Errorf("external UI URL IP is not publicly routable")
		}
	}
	return nil
}

func (u *UIUpdater) downloadUI() error {
	if err := validateExternalUIURL(u.externalUIURL); err != nil {
		return err
	}
	data, err := downloadForBytes(u.externalUIURL)
	if err != nil {
		return fmt.Errorf("can't download file: %w", err)
	}

	parentDir := filepath.Dir(u.externalUIPath)
	if err := os.MkdirAll(parentDir, 0o755); err != nil {
		return fmt.Errorf("create UI parent directory failed: %w", err)
	}
	tmpDir, err := os.MkdirTemp(parentDir, ".downloadUI-tmp-*")
	if err != nil {
		return fmt.Errorf("create UI staging directory failed: %w", err)
	}
	defer os.RemoveAll(tmpDir)

	log.Debugln("extractedFolder: %s", tmpDir)
	err = extract(data, tmpDir)
	if err != nil {
		return fmt.Errorf("can't extract compressed file: %w", err)
	}

	// Standard UI archives (GitHub release/branch zips/tarballs) unpack into a single
	// top-level folder; unwrap it before swapping so index.html lands at externalUIPath root.
	srcDir := tmpDir
	if entries, readErr := os.ReadDir(tmpDir); readErr == nil && len(entries) == 1 && entries[0].IsDir() {
		srcDir = filepath.Join(tmpDir, entries[0].Name())
	}

	backupDir := ""
	if _, lstatErr := os.Lstat(u.externalUIPath); lstatErr == nil {
		// Create a unique sibling path on the same filesystem for atomic rollback.
		probeDir, mkErr := os.MkdirTemp(parentDir, ".downloadUI-bak-*")
		if mkErr != nil {
			return fmt.Errorf("prepare UI backup path failed: %w", mkErr)
		}
		_ = os.Remove(probeDir)
		if err = os.Rename(u.externalUIPath, probeDir); err != nil {
			return fmt.Errorf("backup existing UI folder failed: %w", err)
		}
		backupDir = probeDir
	}

	restoreBackup := func() {
		if backupDir != "" {
			_ = os.RemoveAll(u.externalUIPath)
			if restoreErr := os.Rename(backupDir, u.externalUIPath); restoreErr != nil {
				_ = os.RemoveAll(backupDir)
			}
		}
	}

	if err = os.Rename(srcDir, u.externalUIPath); err != nil {
		if prepErr := u.prepareUIPath(); prepErr != nil {
			restoreBackup()
			return fmt.Errorf("prepare UI path failed: %w", prepErr)
		}
		if moveErr := moveDir(srcDir, u.externalUIPath); moveErr != nil {
			restoreBackup()
			return fmt.Errorf("move UI folder failed: %w", moveErr)
		}
	}
	if backupDir != "" {
		_ = os.RemoveAll(backupDir)
	}
	return nil
}

func (u *UIUpdater) prepareUIPath() error {
	if _, err := os.Lstat(u.externalUIPath); os.IsNotExist(err) {
		log.Infoln("dir %s does not exist, creating", u.externalUIPath)
		if mkErr := os.MkdirAll(u.externalUIPath, 0o755); mkErr != nil {
			log.Warnln("create dir %s error: %s", u.externalUIPath, mkErr)
			return mkErr
		}
	}
	return nil
}

const maxUIEntries = 16384
const maxUIBytes = 256 << 20

func unzip(data []byte, dest string) error {
	r, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return err
	}

	if len(r.File) > maxUIEntries {
		return fmt.Errorf("too many UI entries")
	}
	remaining := int64(maxUIBytes)

	for _, f := range r.File {
		if f.UncompressedSize64 > uint64(remaining) {
			return fmt.Errorf("UI archive exceeds 256 MiB")
		}
		fpath := filepath.Join(dest, f.Name)

		if !inDest(fpath, dest) {
			return fmt.Errorf("invalid file path: %s", fpath)
		}
		info := f.FileInfo()
		if info.IsDir() {
			os.MkdirAll(fpath, os.ModePerm)
			continue
		}
		if info.Mode()&os.ModeSymlink != 0 {
			continue // disallow symlink
		}
		if err = os.MkdirAll(filepath.Dir(fpath), os.ModePerm); err != nil {
			return err
		}
		outFile, err := os.OpenFile(fpath, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, f.Mode().Perm())
		if err != nil {
			return err
		}
		rc, err := f.Open()
		if err != nil {
			_ = outFile.Close()
			return err
		}
		written, err := io.Copy(outFile, io.LimitReader(rc, remaining+1))
		outFile.Close()
		rc.Close()
		if err != nil {
			return err
		}
		if written > remaining {
			_ = os.Remove(fpath)
			return fmt.Errorf("UI archive exceeds 256 MiB")
		}
		remaining -= written
	}
	return nil
}

func untgz(data []byte, dest string) error {
	gzr, err := gzip.NewReader(bytes.NewReader(data))
	if err != nil {
		return err
	}
	defer gzr.Close()

	tr := tar.NewReader(io.LimitReader(gzr, maxUIBytes+maxUIEntries*1024))
	remaining := int64(maxUIBytes)
	for i := 0; ; i++ {
		header, err := tr.Next()
		if err == io.EOF {
			break
		}
		if err != nil {
			return err
		}

		if i >= maxUIEntries || header.Size < 0 || header.Size > remaining {
			return fmt.Errorf("UI archive exceeds extraction limits")
		}
		remaining -= header.Size
		fpath := filepath.Join(dest, header.Name)

		if !inDest(fpath, dest) {
			return fmt.Errorf("invalid file path: %s", fpath)
		}

		switch header.Typeflag {
		case tar.TypeDir:
			if err = os.MkdirAll(fpath, os.FileMode(header.Mode).Perm()|0o700); err != nil {
				return err
			}
		case tar.TypeReg:
			if err = os.MkdirAll(filepath.Dir(fpath), os.ModePerm); err != nil {
				return err
			}
			outFile, err := os.OpenFile(fpath, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, os.FileMode(header.Mode).Perm())
			if err != nil {
				return err
			}
			if _, err := io.Copy(outFile, tr); err != nil {
				outFile.Close()
				return err
			}
			outFile.Close()
		}
	}
	return nil
}

func extract(data []byte, dest string) error {
	fileType := detectFileType(data)
	log.Debugln("compression Type: %s", fileType)
	switch fileType {
	case typeZip:
		return unzip(data, dest)
	case typeTarGzip:
		return untgz(data, dest)
	default:
		return fmt.Errorf("unknown or unsupported file type")
	}
}

func cleanTarPath(path string) string {
	// remove prefix ./ or ../
	path = strings.TrimPrefix(path, "./")
	path = strings.TrimPrefix(path, "../")

	// normalize path
	path = filepath.Clean(path)

	// transfer delimiters to system std
	path = filepath.FromSlash(path)

	// remove prefix path delimiters
	path = strings.TrimPrefix(path, string(os.PathSeparator))

	return path
}

func cleanup(root string) error {
	dirEntryList, err := os.ReadDir(root)
	if err != nil {
		return err
	}

	for _, dirEntry := range dirEntryList {
		err = os.RemoveAll(filepath.Join(root, dirEntry.Name()))
		if err != nil {
			return err
		}
	}
	return nil
}

func moveDir(src string, dst string) error {
	dirEntryList, err := os.ReadDir(src)
	if err != nil {
		return err
	}

	if len(dirEntryList) == 1 && dirEntryList[0].IsDir() {
		src = filepath.Join(src, dirEntryList[0].Name())
		log.Debugln("match the singleRoot: %s", src)
		dirEntryList, err = os.ReadDir(src)
		if err != nil {
			return err
		}
	}

	for _, dirEntry := range dirEntryList {
		srcPath := filepath.Join(src, dirEntry.Name())
		dstPath := filepath.Join(dst, dirEntry.Name())
		err = os.Rename(srcPath, dstPath)
		if err != nil {
			// Fallback for invalid cross-device link (errno:18).
			if errors.Is(err, syscall.Errno(18)) {
				err = copyAll(srcPath, dstPath)
				_ = os.RemoveAll(srcPath)
			}
		}
		if err != nil {
			return err
		}
	}
	return nil
}

// copyAll copy the src path and any children it contains to dst
// modify from [os.CopyFS]
func copyAll(src, dst string) error {
	return filepath.Walk(src, func(path string, info os.FileInfo, err error) error {
		if err != nil {
			return err
		}
		fpath, err := filepath.Rel(src, path)
		if err != nil {
			return err
		}
		newPath := filepath.Join(dst, fpath)

		switch info.Mode().Type() {
		case os.ModeDir:
			return os.MkdirAll(newPath, info.Mode().Perm())
		case os.ModeSymlink:
			target, err := os.Readlink(path)
			if err != nil {
				return err
			}
			return os.Symlink(target, newPath)
		case 0:
			r, err := os.Open(path)
			if err != nil {
				return err
			}
			defer r.Close()
			w, err := os.OpenFile(newPath, os.O_CREATE|os.O_EXCL|os.O_WRONLY, info.Mode().Perm())
			if err != nil {
				return err
			}

			if _, err := io.Copy(w, r); err != nil {
				w.Close()
				return &os.PathError{Op: "Copy", Path: newPath, Err: err}
			}
			return w.Close()
		default:
			return &os.PathError{Op: "CopyFS", Path: path, Err: os.ErrInvalid}
		}
	})
}

func inDest(fpath, dest string) bool {
	if rel, err := filepath.Rel(dest, fpath); err == nil {
		if filepath.IsLocal(rel) {
			return true
		}
	}
	return false
}
