package adapter

import "testing"

func TestMieruProxyDecodesUpstreamAndBridgeOptions(t *testing.T) {
	proxy, err := ParseProxy(map[string]any{
		"type": "mieru", "name": "local-test", "server": "127.0.0.1", "port": 443,
		"username": "test", "password": "testpw", "transport": "UDP", "mtu": 1350,
		"multiplexing": "MULTIPLEXING_MIDDLE", "udp": true,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer proxy.Close()
	if proxy.Name() != "local-test" || !proxy.SupportUDP() {
		t.Fatal("lost embedded Mieru options")
	}
}
