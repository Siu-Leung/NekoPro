package main

import (
	"testing"

	"github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/logger"
	"github.com/sagernet/sing/service"
)

// Only use this fixture for tests that talk to literal loopback addresses.
// Host interface discovery is not part of these protocol tests.
func startLoopbackInstance(t *testing.T, options option.Options) *box.Box {
	t.Helper()
	if route := options.Route; route != nil && (route.AutoDetectInterface || route.DefaultInterface != "") {
		t.Fatal("loopback fixture does not support route interface selection")
	}
	// ContextWith registers into the existing registry, so clone it first.
	ctx := service.ExtendContext(globalCtx)
	service.MustRegister[adapter.PlatformInterface](ctx, loopbackPlatform{})
	return startInstanceWithContext(t, ctx, options)
}

// The embedded interface intentionally fails fast if a test unexpectedly
// depends on any platform capability not implemented here.
type loopbackPlatform struct{ adapter.PlatformInterface }

func (loopbackPlatform) Initialize(adapter.NetworkManager) error  { return nil }
func (loopbackPlatform) UsePlatformDefaultInterfaceMonitor() bool { return true }
func (loopbackPlatform) CreateDefaultInterfaceMonitor(logger.Logger) tun.DefaultInterfaceMonitor {
	return nil
}
func (loopbackPlatform) UsePlatformNetworkInterfaces() bool          { return false }
func (loopbackPlatform) UsePlatformAutoDetectInterfaceControl() bool { return false }
func (loopbackPlatform) UsePlatformInterface() bool                  { return false }
func (loopbackPlatform) UnderNetworkExtension() bool                 { return false }
