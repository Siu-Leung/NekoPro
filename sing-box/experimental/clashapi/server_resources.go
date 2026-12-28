package clashapi

import (
	"archive/zip"
	"context"
	"crypto/tls"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing/common"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/common/ntp"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/filemanager"
)

func (s *Server) checkAndDownloadExternalUI() {
	if s.externalUI == "" {
		return
	}
	// Fallback check for Android relative paths: if s.externalUI doesn't exist, check common fallback paths
	if _, err := os.Stat(s.externalUI); err != nil {
		fallbacks := []string{
			"metacubexd",
			"../files/metacubexd",
			"yacd",
			"../files/yacd",
		}
		for _, fb := range fallbacks {
			if fi, err := os.Stat(fb); err == nil && fi.IsDir() {
				s.externalUI = fb
				break
			}
		}
	}
	entries, err := filemanager.ReadDir(s.ctx, s.externalUI)
	if err != nil {
		filemanager.MkdirAll(s.ctx, s.externalUI, 0o755)
	}
	if len(entries) == 0 {
		s.logger.Warn("external ui folder empty at: ", s.externalUI)
	}
}

// resolveBuiltInPanelDir locates an extracted built-in dashboard directory (`metacubexd` or `yacd`)
// adjacent to `externalUI` (e.g. `<filesDir>/metacubexd` and `<filesDir>/yacd`) so both panels can
// be served simultaneously on isolated routes without restarting the core or colliding on `/ui/` SW scope.
func resolveBuiltInPanelDir(externalUI string, panelName string) string {
	if panelName == "" || strings.ContainsAny(panelName, `/\`) || panelName == "." || panelName == ".." {
		return ""
	}
	var candidates []string
	if trimmed := strings.TrimSpace(externalUI); trimmed != "" {
		cleaned := filepath.Clean(trimmed)
		if filepath.Base(cleaned) == panelName {
			candidates = append(candidates, cleaned)
		}
		if parent := filepath.Dir(cleaned); parent != "" {
			candidates = append(candidates, filepath.Join(parent, panelName))
		}
	}
	candidates = append(candidates, panelName, filepath.Join("../files", panelName))
	for _, candidate := range candidates {
		if fi, err := os.Stat(candidate); err == nil && fi.IsDir() {
			return candidate
		}
	}
	return ""
}

const maxExternalUIRedirects = 5

var externalUIDownloadTimeout = 2 * time.Minute

func isDisallowedExternalUIIP(addr netip.Addr) bool {
	if !addr.IsValid() || addr.Zone() != "" {
		return true
	}
	addr = addr.Unmap()
	if !addr.IsGlobalUnicast() ||
		addr.IsPrivate() ||
		addr.IsLoopback() ||
		addr.IsLinkLocalUnicast() ||
		addr.IsLinkLocalMulticast() ||
		addr.IsMulticast() ||
		addr.IsUnspecified() {
		return true
	}
	if addr.Is4() {
		b := addr.As4()
		// Block RFC 6598 CGNAT (100.64.0.0/10), RFC 2544 / FakeIP (198.18.0.0/15),
		// "this network" (0.0.0.0/8), IETF protocol assignments (192.0.0.0/24),
		// documentation ranges (192.0.2.0/24, 198.51.100.0/24, 203.0.113.0/24),
		// and Class E reserved/broadcast (240.0.0.0/4).
		if b[0] == 0 {
			return true
		}
		if b[0] == 100 && (b[1]&0xC0) == 64 {
			return true
		}
		if b[0] == 192 && b[1] == 0 && (b[2] == 0 || b[2] == 2) {
			return true
		}
		if b[0] == 198 && (b[1] == 18 || b[1] == 19) {
			return true
		}
		if b[0] == 198 && b[1] == 51 && b[2] == 100 {
			return true
		}
		if b[0] == 203 && b[1] == 0 && b[2] == 113 {
			return true
		}
		if b[0] >= 240 {
			return true
		}
		return false
	}
	if addr.Is6() {
		b := addr.As16()
		// Well-known NAT64 prefix 64:ff9b::/96 -> validate embedded IPv4 address.
		if b[0] == 0x00 && b[1] == 0x64 && b[2] == 0xff && b[3] == 0x9b &&
			b[4] == 0 && b[5] == 0 && b[6] == 0 && b[7] == 0 &&
			b[8] == 0 && b[9] == 0 && b[10] == 0 && b[11] == 0 {
			return isDisallowedExternalUIIP(netip.AddrFrom4([4]byte{b[12], b[13], b[14], b[15]}))
		}
		// Local-use NAT64 prefix 64:ff9b:1::/48 -> always disallowed.
		if b[0] == 0x00 && b[1] == 0x64 && b[2] == 0xff && b[3] == 0x9b && b[4] == 0x00 && b[5] == 0x01 {
			return true
		}
		// 6to4 prefix 2002::/16 -> validate embedded IPv4 address.
		if b[0] == 0x20 && b[1] == 0x02 {
			return isDisallowedExternalUIIP(netip.AddrFrom4([4]byte{b[2], b[3], b[4], b[5]}))
		}
		// Teredo prefix 2001:0000::/32 -> validate obfuscated embedded IPv4 client address.
		if b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x00 && b[3] == 0x00 {
			return isDisallowedExternalUIIP(netip.AddrFrom4([4]byte{^b[12], ^b[13], ^b[14], ^b[15]}))
		}
		// Deprecated IPv4-compatible ::/96.
		if b[0] == 0 && b[1] == 0 && b[2] == 0 && b[3] == 0 &&
			b[4] == 0 && b[5] == 0 && b[6] == 0 && b[7] == 0 &&
			b[8] == 0 && b[9] == 0 && b[10] == 0 && b[11] == 0 {
			return true
		}
		// Deprecated site-local fec0::/10.
		if b[0] == 0xfe && (b[1]&0xc0) == 0xc0 {
			return true
		}
		// Discard-only prefix 100::/64.
		if b[0] == 0x01 && b[1] == 0x00 && b[2] == 0 && b[3] == 0 &&
			b[4] == 0 && b[5] == 0 && b[6] == 0 && b[7] == 0 {
			return true
		}
		// Documentation prefix 2001:db8::/32.
		if b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0d && b[3] == 0xb8 {
			return true
		}
	}
	return false
}

func validateExternalUIDownloadURL(rawURL string) error {
	trimmed := strings.TrimSpace(rawURL)
	if trimmed == "" || trimmed != rawURL {
		return E.New("invalid external_ui_download_url")
	}
	for i := 0; i < len(trimmed); i++ {
		if trimmed[i] <= 0x20 || trimmed[i] == 0x7f {
			return E.New("invalid control characters in external_ui_download_url")
		}
	}
	parsed, err := url.Parse(trimmed)
	if err != nil || parsed == nil {
		return E.New("invalid external_ui_download_url: ", err)
	}
	if !strings.EqualFold(parsed.Scheme, "https") {
		return E.New("external_ui_download_url must use https")
	}
	if parsed.User != nil {
		return E.New("external_ui_download_url must not contain userinfo credentials")
	}
	host := strings.ToLower(strings.TrimSuffix(parsed.Hostname(), "."))
	if host == "" {
		return E.New("external_ui_download_url missing host")
	}
	if host == "localhost" || strings.HasSuffix(host, ".localhost") {
		return E.New("external_ui_download_url host is not allowed: ", host)
	}
	if ip, parseErr := netip.ParseAddr(host); parseErr == nil {
		if isDisallowedExternalUIIP(ip) {
			return E.New("external_ui_download_url IP is not publicly routable: ", host)
		}
	}
	return nil
}

func (s *Server) resolvePublicHostIPs(ctx context.Context, host string) ([]netip.Addr, error) {
	var (
		resolved []netip.Addr
		err      error
	)
	if s != nil && s.dnsRouter != nil {
		var tr adapter.DNSTransport
		if s.ctx != nil {
			if mgr := service.FromContext[adapter.DNSTransportManager](s.ctx); mgr != nil {
				if candidate, ok := mgr.Transport("dns-remote"); ok && candidate != nil && candidate.Type() != C.DNSTypeFakeIP {
					tr = candidate
				} else if def := mgr.Default(); def != nil && def.Type() != C.DNSTypeFakeIP {
					tr = def
				} else {
					for _, candidate := range mgr.Transports() {
						if candidate != nil && candidate.Type() != C.DNSTypeFakeIP {
							tr = candidate
							break
						}
					}
				}
			}
		}
		if tr != nil {
			resolved, err = s.dnsRouter.Lookup(ctx, host, adapter.DNSQueryOptions{Transport: tr})
		} else {
			resolved, err = net.DefaultResolver.LookupNetIP(ctx, "ip", host)
		}
	} else {
		resolved, err = net.DefaultResolver.LookupNetIP(ctx, "ip", host)
	}
	if err != nil {
		return nil, err
	}
	if len(resolved) == 0 {
		return nil, E.New("host resolved to no addresses: ", host)
	}
	publicIPs := make([]netip.Addr, 0, len(resolved))
	for _, ip := range resolved {
		unmapped := ip.Unmap()
		if isDisallowedExternalUIIP(unmapped) {
			return nil, E.New("refusing connection to non-public IP ", unmapped.String(), " resolved from ", host)
		}
		publicIPs = append(publicIPs, unmapped)
	}
	return publicIPs, nil
}

func (s *Server) downloadExternalUI() error {
	s.externalUIMu.Lock()
	defer s.externalUIMu.Unlock()

	targetDir := filepath.Clean(strings.TrimSpace(s.externalUI))
	if targetDir == "" || targetDir == "." || targetDir == string(os.PathSeparator) {
		return E.New("invalid external UI destination directory: ", s.externalUI)
	}

	// WHY: Never silently pull a hardcoded third-party Yacd archive when external_ui_download_url
	// is unset — doing so overwrites NekoPro's bundled offline metacubexd directory in place.
	downloadURL := strings.TrimSpace(s.externalUIDownloadURL)
	if downloadURL == "" {
		return E.New("external_ui_download_url is not configured; bundled offline dashboard is managed by the app")
	}
	if s.externalUITestHTTPClient == nil {
		if err := validateExternalUIDownloadURL(downloadURL); err != nil {
			return err
		}
	}

	var detour adapter.Outbound
	if s.externalUIDownloadDetour != "" {
		if s.outbound == nil {
			return E.New("outbound manager unavailable for detour: ", s.externalUIDownloadDetour)
		}
		outbound, loaded := s.outbound.Outbound(s.externalUIDownloadDetour)
		if !loaded {
			return E.New("detour outbound not found: ", s.externalUIDownloadDetour)
		}
		detour = outbound
	} else if s.outbound != nil {
		detour = s.outbound.Default()
	}
	if detour != nil && s.logger != nil {
		s.logger.Info("downloading external ui using outbound/", detour.Type(), "[", detour.Tag(), "]")
	}

	baseCtx := s.ctx
	if baseCtx == nil {
		baseCtx = context.Background()
	}
	downloadCtx, cancel := context.WithTimeout(baseCtx, externalUIDownloadTimeout)
	defer cancel()

	rawDialer := &net.Dialer{Timeout: C.TCPTimeout}
	dialFn := func(ctx context.Context, network, addr string) (net.Conn, error) {
		host, port, splitErr := net.SplitHostPort(addr)
		if splitErr != nil {
			return nil, splitErr
		}
		if ip, parseErr := netip.ParseAddr(host); parseErr == nil {
			if isDisallowedExternalUIIP(ip) {
				return nil, E.New("refusing external UI connection to non-public IP: ", ip.String())
			}
			return rawDialer.DialContext(ctx, network, net.JoinHostPort(ip.String(), port))
		}
		resolved, lookupErr := net.DefaultResolver.LookupNetIP(ctx, "ip", host)
		if lookupErr != nil {
			return nil, lookupErr
		}
		for _, ip := range resolved {
			if !isDisallowedExternalUIIP(ip) {
				return rawDialer.DialContext(ctx, network, net.JoinHostPort(ip.Unmap().String(), port))
			}
		}
		return nil, E.New("external UI host resolved only to non-public IPs: ", host)
	}
	if detour != nil {
		dialFn = func(ctx context.Context, network, addr string) (net.Conn, error) {
			dest := M.ParseSocksaddr(addr)
			if dest.IsIP() {
				if isDisallowedExternalUIIP(dest.Addr) {
					return nil, E.New("refusing external UI detour connection to non-public IP: ", dest.Addr.String())
				}
				return detour.DialContext(ctx, network, dest)
			}
			resolved, lookupErr := s.resolvePublicHostIPs(ctx, dest.Fqdn)
			if lookupErr != nil {
				return nil, lookupErr
			}
			var lastErr error
			for _, ip := range resolved {
				conn, dialErr := detour.DialContext(ctx, network, M.SocksaddrFrom(ip, dest.Port))
				if dialErr == nil {
					return conn, nil
				}
				lastErr = dialErr
				if ctx.Err() != nil {
					break
				}
			}
			if lastErr != nil {
				return nil, lastErr
			}
			return nil, E.New("external UI host resolved only to non-public IPs: ", dest.Fqdn)
		}
	}
	httpClient := s.externalUITestHTTPClient
	if httpClient == nil {
		httpClient = &http.Client{
			Timeout: externalUIDownloadTimeout,
			CheckRedirect: func(req *http.Request, via []*http.Request) error {
				if len(via) >= maxExternalUIRedirects {
					return E.New("external UI download exceeded maximum redirects")
				}
				return validateExternalUIDownloadURL(req.URL.String())
			},
			Transport: &http.Transport{
				ForceAttemptHTTP2:     true,
				TLSHandshakeTimeout:   C.TCPTimeout,
				ResponseHeaderTimeout: C.TCPTimeout,
				DialContext:           dialFn,
				TLSClientConfig: &tls.Config{
					Time:    ntp.TimeFuncFromContext(baseCtx),
					RootCAs: adapter.RootPoolFromContext(baseCtx),
				},
			},
		}
		defer httpClient.CloseIdleConnections()
	}

	request, err := http.NewRequestWithContext(downloadCtx, http.MethodGet, downloadURL, nil)
	if err != nil {
		return err
	}
	response, err := httpClient.Do(request)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return E.New("download external ui failed: ", response.Status)
	}
	if response.ContentLength > maxExternalUICompressedBytes {
		return E.New("external UI archive exceeds compressed size limit")
	}

	resolvedTargetDir := filemanager.BasePath(baseCtx, targetDir)
	parentDir := filepath.Dir(resolvedTargetDir)
	if err := filemanager.MkdirAll(baseCtx, parentDir, 0o755); err != nil {
		return err
	}
	stageDir, err := os.MkdirTemp(parentDir, "."+filepath.Base(resolvedTargetDir)+".stage-*")
	if err != nil {
		return err
	}
	defer func() {
		_ = filemanager.RemoveAll(baseCtx, stageDir)
	}()

	if err := s.downloadZIP(io.LimitReader(response.Body, maxExternalUICompressedBytes+1), stageDir); err != nil {
		return err
	}
	entries, err := filemanager.ReadDir(baseCtx, stageDir)
	if err != nil {
		return err
	}
	if len(entries) == 0 {
		return E.New("external UI archive contained no files")
	}
	return swapExternalUIDirectory(baseCtx, stageDir, resolvedTargetDir)
}

func swapExternalUIDirectory(ctx context.Context, stageDir string, targetDir string) error {
	if _, statErr := filemanager.Stat(ctx, targetDir); os.IsNotExist(statErr) {
		return filemanager.Rename(ctx, stageDir, targetDir)
	}
	backupDir := targetDir + ".bak." + strconv.Itoa(os.Getpid())
	_ = filemanager.RemoveAll(ctx, backupDir)
	if err := filemanager.Rename(ctx, targetDir, backupDir); err != nil {
		return err
	}
	if err := filemanager.Rename(ctx, stageDir, targetDir); err != nil {
		_ = filemanager.Rename(ctx, backupDir, targetDir)
		return err
	}
	_ = filemanager.RemoveAll(ctx, backupDir)
	return nil
}

const (
	maxExternalUICompressedBytes int64 = 128 << 20
	maxExternalUIFileBytes       int64 = 64 << 20
	maxExternalUITotalBytes      int64 = 128 << 20
	maxExternalUIZipEntries            = 4096
)

func (s *Server) downloadZIP(body io.Reader, output string) error {
	baseCtx := s.ctx
	if baseCtx == nil {
		baseCtx = context.Background()
	}
	targetRoot := output
	if strings.TrimSpace(targetRoot) == "" {
		targetRoot = s.externalUI
	}
	baseDir := filepath.Clean(targetRoot)
	if baseDir == "" || baseDir == "." || baseDir == string(os.PathSeparator) {
		return E.New("invalid external UI destination directory: ", targetRoot)
	}
	baseDirPrefix := baseDir + string(os.PathSeparator)

	tempFile, err := filemanager.CreateTemp(baseCtx, "external-ui.zip")
	if err != nil {
		return err
	}
	defer filemanager.Remove(baseCtx, tempFile.Name())
	copiedCompressed, err := io.Copy(tempFile, io.LimitReader(body, maxExternalUICompressedBytes+1))
	closeErr := tempFile.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	if copiedCompressed > maxExternalUICompressedBytes {
		return E.New("external UI archive exceeds compressed size limit")
	}

	reader, err := zip.OpenReader(tempFile.Name())
	if err != nil {
		return err
	}
	defer reader.Close()
	if len(reader.File) > maxExternalUIZipEntries {
		return E.New("external UI archive contains too many entries: ", len(reader.File))
	}

	trimDir := zipIsInSingleDirectory(reader.File)
	var totalExtracted int64
	for _, file := range reader.File {
		// WHY: Reject symlinks before directory checks so a crafted archive cannot
		// plant a directory symlink inside externalUI and write subsequent files outside baseDir.
		if file.Mode()&os.ModeSymlink != 0 {
			return E.New("symlink entry is not allowed in external UI archive: ", file.Name)
		}
		normalizedName := strings.ReplaceAll(file.Name, "\\", "/")
		rawSegments := strings.Split(normalizedName, "/")
		for _, seg := range rawSegments {
			if seg == ".." {
				return E.New("path traversal entry in external UI archive: ", file.Name)
			}
		}
		if file.FileInfo().IsDir() {
			continue
		}
		pathElements := rawSegments
		if trimDir && len(pathElements) > 0 {
			pathElements = pathElements[1:]
		}
		cleanElements := make([]string, 0, len(pathElements))
		for _, elem := range pathElements {
			if elem != "" && elem != "." {
				cleanElements = append(cleanElements, elem)
			}
		}
		if len(cleanElements) == 0 {
			continue
		}
		if !filepath.IsLocal(filepath.Join(cleanElements...)) {
			return E.New("invalid external UI archive entry: ", file.Name)
		}

		targetPath := filepath.Clean(filepath.Join(append([]string{baseDir}, cleanElements...)...))
		if !strings.HasPrefix(targetPath, baseDirPrefix) {
			return E.New("illegal file path in external UI archive: ", file.Name)
		}
		if file.UncompressedSize64 > uint64(maxExternalUIFileBytes) {
			return E.New("external UI entry exceeds file size limit: ", file.Name)
		}

		remainingTotal := maxExternalUITotalBytes - totalExtracted
		if remainingTotal <= 0 {
			return E.New("external UI archive exceeds cumulative extraction limit")
		}
		entryLimit := min(maxExternalUIFileBytes, remainingTotal)

		saveDirectory := filepath.Dir(targetPath)
		if !strings.HasPrefix(saveDirectory+string(os.PathSeparator), baseDirPrefix) {
			return E.New("illegal directory path in external UI archive: ", file.Name)
		}
		err = filemanager.MkdirAll(baseCtx, saveDirectory, 0o755)
		if err != nil {
			return err
		}
		written, err := downloadZIPEntryBounded(baseCtx, file, targetPath, entryLimit)
		if err != nil {
			return err
		}
		totalExtracted += written
	}
	return nil
}

func downloadZIPEntryBounded(ctx context.Context, zipFile *zip.File, savePath string, maxBytes int64) (int64, error) {
	saveFile, err := filemanager.Create(ctx, savePath)
	if err != nil {
		return 0, err
	}
	reader, err := zipFile.Open()
	if err != nil {
		_ = saveFile.Close()
		_ = filemanager.Remove(ctx, savePath)
		return 0, err
	}
	written, copyErr := io.Copy(saveFile, io.LimitReader(reader, maxBytes+1))
	closeErr := common.Close(reader, saveFile)
	if copyErr != nil {
		_ = filemanager.Remove(ctx, savePath)
		return 0, copyErr
	}
	if closeErr != nil {
		_ = filemanager.Remove(ctx, savePath)
		return 0, closeErr
	}
	if written > maxBytes {
		_ = filemanager.Remove(ctx, savePath)
		return 0, E.New("external UI entry exceeds extraction byte limit: ", zipFile.Name)
	}
	return written, nil
}

func removeAllInDirectory(ctx context.Context, directory string) {
	dirEntries, err := filemanager.ReadDir(ctx, directory)
	if err != nil {
		return
	}
	for _, dirEntry := range dirEntries {
		filemanager.RemoveAll(ctx, filepath.Join(directory, dirEntry.Name()))
	}
}

func zipIsInSingleDirectory(files []*zip.File) bool {
	var singleDirectory string
	for _, file := range files {
		if file.FileInfo().IsDir() {
			continue
		}
		normalizedName := strings.ReplaceAll(file.Name, "\\", "/")
		pathElements := strings.Split(normalizedName, "/")
		if len(pathElements) < 2 || pathElements[0] == "" || pathElements[0] == "." {
			return false
		}
		if singleDirectory == "" {
			singleDirectory = pathElements[0]
		} else if singleDirectory != pathElements[0] {
			return false
		}
	}
	return singleDirectory != ""
}
