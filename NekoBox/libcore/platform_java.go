package libcore

import "net/netip"

// TunClientAddresses records only the client hosts added to one VpnService.Builder.
// Android fills it synchronously during OpenTun; it is not shared between boxes.
type TunClientAddresses struct {
	hosts []netip.Addr
}

func (a *TunClientAddresses) Add(host string) {
	if ip, err := netip.ParseAddr(host); err == nil && ip.IsGlobalUnicast() && ip.Zone() == "" {
		a.hosts = append(a.hosts, ip)
	}
}

var intfBox BoxPlatformInterface
var intfNB4A NB4AInterface

var useProcfs bool
var isBgProcess bool

type NB4AInterface interface {
	UseOfficialAssets() bool
	Selector_OnProxySelected(selectorTag string, tag string)
}

type BoxPlatformInterface interface {
	AutoDetectInterfaceControl(fd int32) error
	OpenTun(singTunOptionsJson, tunPlatformOptionsJson string, clientAddresses *TunClientAddresses) (int, error)
	UseProcFS() bool
	FindConnectionOwner(ipProtocol int32, sourceAddress string, sourcePort int32, destinationAddress string, destinationPort int32) (int32, error)
	PackageNameByUid(uid int32) (string, error)
	UIDByPackageName(packageName string) (int32, error)
	WIFIState() string
}
