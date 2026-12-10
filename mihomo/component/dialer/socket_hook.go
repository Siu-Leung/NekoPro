package dialer

import (
	"context"
	"net"
	"sync/atomic"
	"syscall"
)

// SocketControl
// never change type traits because it's used in CMFA
type SocketControl func(network, address string, conn syscall.RawConn) error

// DefaultSocketHook
// never change type traits because it's used in CMFA
var DefaultSocketHook SocketControl

var defaultSocketHook atomic.Pointer[SocketControl]

// SetDefaultSocketHook atomically updates the default socket control hook.
// Passing nil clears the atomic override and falls back to DefaultSocketHook.
func SetDefaultSocketHook(hook SocketControl) {
	if hook == nil {
		defaultSocketHook.Store(nil)
		return
	}
	defaultSocketHook.Store(&hook)
}

// GetDefaultSocketHook returns the active default socket control hook.
// If SetDefaultSocketHook has set a non-nil hook, it takes precedence over
// the legacy DefaultSocketHook variable.
func GetDefaultSocketHook() SocketControl {
	if h := defaultSocketHook.Load(); h != nil {
		return *h
	}
	return DefaultSocketHook
}

func socketHookToToDialer(dialer *net.Dialer, hook SocketControl) {
	addControlToDialer(dialer, func(ctx context.Context, network, address string, c syscall.RawConn) error {
		return hook(network, address, c)
	})
}

func socketHookToListenConfig(lc *net.ListenConfig, hook SocketControl) {
	addControlToListenConfig(lc, func(ctx context.Context, network, address string, c syscall.RawConn) error {
		return hook(network, address, c)
	})
}
