package libcore

import (
	"fmt"
	"libcore/device"
	"os"
	"path/filepath"
	"runtime/debug"
	"strings"

	"log"

	"github.com/matsuridayo/libneko/neko_common"
	"github.com/matsuridayo/libneko/neko_log"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/nekoutils"
	"github.com/sagernet/sing-box/option"
	"golang.org/x/sys/unix"
)

const (
	minLogBufSizeKb int32 = 50
	maxLogBufSizeKb int32 = 8192
)

// clampLogBufSizeBytes bounds the user-configured log ring size to [50 KiB, 8 MiB]
// so 32-bit architectures never overflow `int(kb)*1024` and 64-bit architectures
// never allocate hundreds of MiB during startup truncation in `neko_log.SetupLog`.
func clampLogBufSizeBytes(sizeKb int32) int {
	if sizeKb < minLogBufSizeKb {
		sizeKb = minLogBufSizeKb
	} else if sizeKb > maxLogBufSizeKb {
		sizeKb = maxLogBufSizeKb
	}
	return int(sizeKb) * 1024
}

func NekoLogPrintln(s string) {
	log.Println(s)
}

func NekoLogClear() {
	if lw := neko_log.GetLogWriter(); lw != nil {
		lw.Truncate()
	}
}

func ForceGc() {
	go debug.FreeOSMemory()
}

func InitCore(process, cachePath, internalAssets, externalAssets string,
	maxLogSizeKb int32, logEnable bool,
	if1 NB4AInterface, if2 BoxPlatformInterface, if3 LocalDNSTransport,
) {
	defer device.DeferPanicToError("InitCore", func(err error) { log.Println(err) })
	isBgProcess = strings.HasSuffix(process, ":bg")

	neko_common.RunMode = neko_common.RunMode_NekoBoxForAndroid
	intfNB4A = if1
	intfBox = if2
	if if2 != nil {
		useProcfs = if2.UseProcFS()
	}
	gLocalDNSTransport.Store(newPlatformTransport(if3, "", option.LocalDNSServerOptions{}))

	// Working dir
	tmp := filepath.Join(cachePath, "../no_backup")
	_ = os.MkdirAll(tmp, 0700)
	_ = os.Chmod(tmp, 0700)
	_ = os.Chdir(tmp)

	// sing-box fs
	C.AddResourcePath(externalAssets)
	externalAssetsPath = externalAssets
	internalAssetsPath = internalAssets

	// Set up log before asset extraction so any extraction/validation failures are captured in neko.log.
	neko_log.SetLogWriterDisable(!logEnable)
	neko_log.TruncateOnStart = isBgProcess
	neko_log.SetupLog(clampLogBufSizeBytes(maxLogSizeKb), filepath.Join(cachePath, "neko.log"))

	// Extract bundled assets off the Main thread; box/geo/UI entry points await EnsureAssetsReady().
	launchAsyncExtractAssets()

	// certs: load synchronously from app-private internal storage before any TLS
	// connections start, appending to system roots rather than replacing them.
	if internalAssetsPath != "" {
		if pem, err := os.ReadFile(filepath.Join(internalAssetsPath, "ca.pem")); err == nil {
			updateRootCACerts(pem)
		}
	}

	// nekoutils
	if intfNB4A != nil {
		nekoutils.Selector_OnProxySelected = intfNB4A.Selector_OnProxySelected
	} else {
		nekoutils.Selector_OnProxySelected = nil
	}

	// Set up some component
	go func() {
		defer device.DeferPanicToError("InitCore-go", func(err error) { log.Println(err) })
		device.GoDebug(process)
	}()
}

const (
	protectSocketTimeoutSec  = 1
	protectSocketTimeoutUsec = 500 * 1000
)

func sendFdToProtect(fd int, path string) error {
	socketFd, err := unix.Socket(unix.AF_UNIX, unix.SOCK_STREAM|unix.SOCK_CLOEXEC, 0)
	if err != nil {
		return fmt.Errorf("failed to create unix socket: %w", err)
	}
	defer unix.Close(socketFd)

	timeout := unix.Timeval{
		Sec:  protectSocketTimeoutSec,
		Usec: protectSocketTimeoutUsec,
	}

	_ = unix.SetsockoptTimeval(socketFd, unix.SOL_SOCKET, unix.SO_RCVTIMEO, &timeout)
	_ = unix.SetsockoptTimeval(socketFd, unix.SOL_SOCKET, unix.SO_SNDTIMEO, &timeout)

	sa := &unix.SockaddrUnix{Name: path}
	for {
		err = unix.Connect(socketFd, sa)
		if err != unix.EINTR {
			break
		}
	}
	if err != nil {
		return fmt.Errorf("failed to connect: %w", err)
	}

	rights := unix.UnixRights(fd)
	for {
		err = unix.Sendmsg(socketFd, nil, rights, nil, 0)
		if err != unix.EINTR {
			break
		}
	}
	if err != nil {
		return fmt.Errorf("failed to send: %w", err)
	}

	dummy := []byte{0}
	var n int
	for {
		n, err = unix.Read(socketFd, dummy)
		if err != unix.EINTR {
			break
		}
	}
	if err != nil {
		return fmt.Errorf("failed to receive: %w", err)
	}
	if n != 1 {
		return fmt.Errorf("socket closed unexpectedly")
	}
	if dummy[0] != 1 {
		return fmt.Errorf("protect server rejected fd")
	}
	return nil
}
