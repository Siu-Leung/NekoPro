package main

import (
	"testing"

	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
)

func TestV2RayHTTPUpgrade(t *testing.T) {
	t.Run("self", func(t *testing.T) {
		transport := &option.V2RayTransportOptions{Type: C.V2RayTransportTypeHTTPUpgrade}
		testV2RayTransportSelfWithStarter(t, transport, transport, startLoopbackInstance)
	})
}
