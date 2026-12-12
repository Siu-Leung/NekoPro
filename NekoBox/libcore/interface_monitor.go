package libcore

import (
	"net/netip"
	"slices"
	"sync"

	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/control"
	"github.com/sagernet/sing/common/x/list"
)

// Each box owns its monitor. NetworkManager closes it on shutdown and on
// startup rollback, without affecting a replacement box or a URL test.
type interfaceMonitorStub struct {
	mu      sync.RWMutex
	clients []netip.Addr
	closed  bool
}

func (s *interfaceMonitorStub) setClientAddresses(clients []netip.Addr) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.closed {
		s.clients = slices.Clone(clients)
	}
}

func (s *interfaceMonitorStub) clientAddresses() []netip.Addr {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return slices.Clone(s.clients)
}

func (s *interfaceMonitorStub) Start() error {
	return nil
}

func (s *interfaceMonitorStub) Close() error {
	s.mu.Lock()
	s.closed = true
	s.clients = nil
	s.mu.Unlock()
	return nil
}

func (s *interfaceMonitorStub) DefaultInterface() *control.Interface {
	return nil
}

func (s *interfaceMonitorStub) OverrideAndroidVPN() bool {
	return false
}

func (s *interfaceMonitorStub) AndroidVPNEnabled() bool {
	return false
}

func (s *interfaceMonitorStub) RegisterCallback(callback tun.DefaultInterfaceUpdateCallback) *list.Element[tun.DefaultInterfaceUpdateCallback] {
	return nil
}

func (s *interfaceMonitorStub) UnregisterCallback(element *list.Element[tun.DefaultInterfaceUpdateCallback]) {
}

func (s *interfaceMonitorStub) RegisterMyInterface(interfaceName string) {
}

func (s *interfaceMonitorStub) MyInterfaces() []string {
	return nil
}
