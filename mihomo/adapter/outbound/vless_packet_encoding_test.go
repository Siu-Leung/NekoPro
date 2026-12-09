package outbound

import "testing"

func TestNewVlessPacketEncodingNoneVsUnspecifiedDefault(t *testing.T) {
	const validUUID = "00000000-0000-4000-8000-000000000001"

	cases := []struct {
		name           string
		packetEncoding string
		presetXUDP     bool
		presetPktAddr  bool
		wantXUDP       bool
		wantPacketAddr bool
	}{
		{
			name:           "unspecified defaults to XUDP true",
			packetEncoding: "",
			wantXUDP:       true,
			wantPacketAddr: false,
		},
		{
			name:           "explicit none disables both XUDP and PacketAddr",
			packetEncoding: "none",
			presetXUDP:     true,
			presetPktAddr:  true,
			wantXUDP:       false,
			wantPacketAddr: false,
		},
		{
			name:           "uppercase NONE with whitespace disables both XUDP and PacketAddr",
			packetEncoding: "  NONE ",
			wantXUDP:       false,
			wantPacketAddr: false,
		},
		{
			name:           "packetaddr enables PacketAddr and disables XUDP",
			packetEncoding: "packetaddr",
			presetXUDP:     true,
			wantXUDP:       false,
			wantPacketAddr: true,
		},
		{
			name:           "packet alias enables PacketAddr and disables XUDP",
			packetEncoding: "Packet",
			wantXUDP:       false,
			wantPacketAddr: true,
		},
		{
			name:           "explicit xudp enables XUDP and disables PacketAddr",
			packetEncoding: "xudp",
			presetPktAddr:  true,
			wantXUDP:       true,
			wantPacketAddr: false,
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			v, err := NewVless(VlessOption{
				Name:           "vless-test",
				Server:         "198.51.100.10",
				Port:           443,
				UUID:           validUUID,
				UDP:            true,
				PacketEncoding: tc.packetEncoding,
				XUDP:           tc.presetXUDP,
				PacketAddr:     tc.presetPktAddr,
			})
			if err != nil {
				t.Fatalf("NewVless(%q) failed: %v", tc.packetEncoding, err)
			}
			if v.option.XUDP != tc.wantXUDP || v.ProxyInfo().XUDP != tc.wantXUDP {
				t.Fatalf("PacketEncoding=%q: XUDP = (option=%v, info=%v), want %v",
					tc.packetEncoding, v.option.XUDP, v.ProxyInfo().XUDP, tc.wantXUDP)
			}
			if v.option.PacketAddr != tc.wantPacketAddr {
				t.Fatalf("PacketEncoding=%q: PacketAddr = %v, want %v",
					tc.packetEncoding, v.option.PacketAddr, tc.wantPacketAddr)
			}
		})
	}
}
