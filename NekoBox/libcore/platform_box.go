package libcore

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"libcore/procfs"
	"log"
	"net"
	"net/netip"
	"os"
	"strconv"
	"strings"
	"sync"
	"syscall"

	"github.com/matsuridayo/libneko/neko_log"
	"github.com/sagernet/sing-box/adapter"
	sblog "github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	tun "github.com/sagernet/sing-tun"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	"golang.org/x/sys/unix"
)

var boxPlatformInterfaceInstance adapter.PlatformInterface = newBoxPlatformInterfaceWrapper(false)

type boxPlatformInterfaceWrapper struct {
	mu             sync.RWMutex
	forTest        bool
	networkManager adapter.NetworkManager
	monitor        interfaceMonitorStub
}

func newBoxPlatformInterfaceWrapper(forTest bool) *boxPlatformInterfaceWrapper {
	return &boxPlatformInterfaceWrapper{forTest: forTest}
}

func (w *boxPlatformInterfaceWrapper) Initialize(networkManager adapter.NetworkManager) error {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.forTest && w.networkManager != nil {
		return nil
	}
	w.networkManager = networkManager
	return nil
}

func (w *boxPlatformInterfaceWrapper) NetworkManager() adapter.NetworkManager {
	w.mu.RLock()
	defer w.mu.RUnlock()
	return w.networkManager
}

func (w *boxPlatformInterfaceWrapper) UsePlatformAutoDetectInterfaceControl() bool {
	return true
}

func (w *boxPlatformInterfaceWrapper) AutoDetectInterfaceControl(fd int) error {
	// call protect_path
	if !isBgProcess {
		err := sendFdToProtect(fd, protectSocketPath)
		if err != nil && !isAbsentProtectSocketError(err) {
			// WHY: Only ignore ENOENT / ECONNREFUSED (no active VPN protect listener).
			// Propagate timeouts, unexpected EOFs, and explicit rejections so UI test
			// sockets fail closed instead of routing unprotected traffic into tun0.
			return err
		}
		return nil
	}
	// bg process call VPNService
	if intfBox == nil {
		return errors.New("platform interface is nil")
	}
	return intfBox.AutoDetectInterfaceControl(int32(fd))
}

func isAbsentProtectSocketError(err error) bool {
	return errors.Is(err, unix.ENOENT) || errors.Is(err, unix.ECONNREFUSED)
}

func dupFDCloexec(fd int) (int, error) {
	for {
		dupFd, err := unix.FcntlInt(uintptr(fd), unix.F_DUPFD_CLOEXEC, 0)
		if err == unix.EINTR {
			continue
		}
		return dupFd, err
	}
}

func (w *boxPlatformInterfaceWrapper) UsePlatformInterface() bool {
	return true
}

// newTunDevice builds the TUN device from the VpnService descriptor. Tests replace it
// because sing-tun probes TUNGETIFF on the fd, which only a real TUN descriptor supports.
var newTunDevice = tun.New

func (w *boxPlatformInterfaceWrapper) OpenInterface(options *tun.Options, platformOptions option.TunPlatformOptions) (tun.Tun, error) {
	if len(options.IncludeUID) > 0 || len(options.ExcludeUID) > 0 {
		return nil, E.New("android: unsupported uid options")
	}
	if len(options.IncludeAndroidUser) > 0 {
		return nil, E.New("android: unsupported android_user option")
	}
	if intfBox == nil {
		return nil, errors.New("platform interface is nil")
	}
	a, _ := json.Marshal(options)
	b, _ := json.Marshal(platformOptions)
	clients := new(TunClientAddresses)
	tunFd, err := intfBox.OpenTun(string(a), string(b), clients)
	if err != nil {
		return nil, fmt.Errorf("intfBox.OpenTun: %v", err)
	}
	dupFd, err := dupFDCloexec(int(tunFd))
	_ = syscall.Close(int(tunFd))
	if err != nil {
		return nil, fmt.Errorf("dup tun fd: %v", err)
	}
	options.FileDescriptor = dupFd
	tunDev, err := newTunDevice(*options)
	if err != nil {
		_ = syscall.Close(dupFd)
		return nil, err
	}
	if !w.forTest {
		w.monitor.setClientAddresses(clients.hosts)
		prefixes := make([]netip.Prefix, 0, len(options.Inet4Address)+len(options.Inet6Address))
		prefixes = append(prefixes, options.Inet4Address...)
		prefixes = append(prefixes, options.Inet6Address...)
		w.monitor.setMyPrefixes(prefixes)
	}
	return tunDev, nil
}

func (w *boxPlatformInterfaceWrapper) ProcessPlatformOptions(options option.TunPlatformOptions) error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) UsePlatformDefaultInterfaceMonitor() bool {
	return true
}

func (w *boxPlatformInterfaceWrapper) CreateDefaultInterfaceMonitor(l logger.Logger) tun.DefaultInterfaceMonitor {
	return &w.monitor
}

func (w *boxPlatformInterfaceWrapper) UsePlatformNetworkInterfaces() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) NetworkInterfaces() ([]adapter.NetworkInterface, error) {
	return nil, errors.New("not implemented")
}

func (w *boxPlatformInterfaceWrapper) UnderNetworkExtension() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) NetworkExtensionIncludeAllNetworks() bool {
	return false
}

// UnderAppStore is required by sing-box 1.14.10; NekoPro never runs as an Apple App Store build.
func (w *boxPlatformInterfaceWrapper) UnderAppStore() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) ClearDNSCache() {
}

func (w *boxPlatformInterfaceWrapper) RequestPermissionForWIFIState() error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) ReadWIFIState(ctx context.Context) adapter.WIFIState {
	if intfBox == nil {
		return adapter.WIFIState{}
	}
	raw := intfBox.WIFIState()
	idx := strings.LastIndex(raw, ",")
	if idx < 0 {
		return adapter.WIFIState{}
	}
	return adapter.WIFIState{
		SSID:  raw[:idx],
		BSSID: raw[idx+1:],
	}
}

func (w *boxPlatformInterfaceWrapper) UsePlatformConnectionOwnerFinder() bool {
	return true
}

func (w *boxPlatformInterfaceWrapper) FindConnectionOwner(request *adapter.FindConnectionOwnerRequest) (*adapter.ConnectionOwner, error) {
	source, err := netip.ParseAddrPort(net.JoinHostPort(request.SourceAddress, strconv.Itoa(int(request.SourcePort))))
	if err != nil {
		return nil, err
	}
	destination, err := netip.ParseAddrPort(net.JoinHostPort(request.DestinationAddress, strconv.Itoa(int(request.DestinationPort))))
	if err != nil {
		return nil, err
	}
	var uid int32
	if useProcfs {
		uid = procfs.ResolveSocketByProcSearch(networkFromProtocol(request.IpProtocol), source, destination)
		if uid == -1 {
			return nil, E.New("procfs: not found")
		}
	} else {
		if intfBox == nil {
			return nil, errors.New("platform interface is nil")
		}
		var err error
		uid, err = intfBox.FindConnectionOwner(request.IpProtocol, request.SourceAddress, request.SourcePort, request.DestinationAddress, request.DestinationPort)
		if err != nil {
			return nil, err
		}
		// ConnectivityManager returns INVALID_UID when there is no owner.
		if uid < 0 {
			return nil, E.New("android: connection owner not found")
		}
	}
	var packageNames []string
	if intfBox != nil {
		if names, err := intfBox.PackageNameByUid(uid); err == nil {
			packageNames = strings.Fields(names)
		}
	}
	return &adapter.ConnectionOwner{
		UserId:              uid,
		AndroidPackageNames: packageNames,
	}, nil
}

func networkFromProtocol(protocol int32) string {
	switch protocol {
	case syscall.IPPROTO_TCP:
		return "tcp"
	case syscall.IPPROTO_UDP:
		return "udp"
	default:
		return "tcp"
	}
}

func (w *boxPlatformInterfaceWrapper) UsePlatformWIFIMonitor() bool {
	return true
}

func (w *boxPlatformInterfaceWrapper) UsePlatformNotification() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) SendNotification(notification *adapter.Notification) error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) CancelNotification(identifier string, typeID int32) error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) MyInterfaceAddress() []netip.Addr {
	return w.monitor.clientAddresses()
}

func (w *boxPlatformInterfaceWrapper) UsePlatformNeighborResolver() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) StartNeighborMonitor(listener adapter.NeighborUpdateListener) error {
	return os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) CloseNeighborMonitor(listener adapter.NeighborUpdateListener) error {
	return os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) UsePlatformShell() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) CheckPlatformShell() error {
	return os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) OpenShellSession(user *adapter.PlatformUser, command string, env []string, term string, rows int32, cols int32) (adapter.ShellSession, error) {
	return nil, os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) LookupUser(username string) (*adapter.PlatformUser, error) {
	return nil, os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) LookupSFTPServer() (string, error) {
	return "", os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) ReadSystemSSHHostKey() ([]byte, error) {
	return nil, os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) TailscaleHostname() string {
	return ""
}

func (w *boxPlatformInterfaceWrapper) UsePlatformBridge() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) CreateBridge(options adapter.BridgeOptions) (adapter.BridgeSession, error) {
	return nil, os.ErrInvalid
}

// io.Writer

var disableSingBoxLog = false

func (w *boxPlatformInterfaceWrapper) Write(p []byte) (n int, err error) {
	// use neko_log
	if !disableSingBoxLog {
		log.Print(stripAnsiEscapeCodes(string(p)))
	}
	return len(p), nil
}

// 日志

type boxPlatformLogWriterWrapper struct {
}

var boxPlatformLogWriter sblog.PlatformWriter = &boxPlatformLogWriterWrapper{}

func (w *boxPlatformLogWriterWrapper) WriteMessage(level sblog.Level, message string) {
	cleaned := stripAnsiEscapeCodes(message)
	if !strings.HasSuffix(cleaned, "\n") {
		cleaned += "\n"
	}
	if lw := neko_log.GetLogWriter(); lw != nil {
		_, _ = lw.Write([]byte(cleaned))
	}
}

// stripAnsiEscapeCodes removes VT100/ANSI CSI escape sequences (e.g. "\x1b[38;5;193m", "\x1b[0m")
// without regex allocation overhead when no ESC byte is present.
func stripAnsiEscapeCodes(input string) string {
	if !strings.ContainsRune(input, '\x1b') {
		return input
	}
	var out strings.Builder
	out.Grow(len(input))
	i := 0
	for i < len(input) {
		if input[i] == '\x1b' && i+1 < len(input) && input[i+1] == '[' {
			j := i + 2
			for j < len(input) && ((input[j] >= '0' && input[j] <= '9') || input[j] == ';' || input[j] == '?') {
				j++
			}
			if j < len(input) && ((input[j] >= 'A' && input[j] <= 'Z') || (input[j] >= 'a' && input[j] <= 'z')) {
				i = j + 1
				continue
			}
		}
		out.WriteByte(input[i])
		i++
	}
	return out.String()
}
