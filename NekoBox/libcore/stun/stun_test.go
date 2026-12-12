package stun

import (
	"bytes"
	"encoding/binary"
	"net"
	"testing"
)

func TestAttributeXorAddrAndRawAddrBoundsAndValidDecoding(t *testing.T) {
	transID := []byte{
		0x21, 0x12, 0xa4, 0x42,
		0x01, 0x02, 0x03, 0x04,
		0x05, 0x06, 0x07, 0x08,
		0x09, 0x0a, 0x0b, 0x0c,
	}

	// Malformed / short / unknown family cases must return nil without panicking.
	malformed := [][]byte{
		nil,
		{},
		{0x00, attributeFamilyIPv4},
		{0x00, attributeFamilyIPv4, 0x12, 0x34, 1, 2, 3},          // IPv4 len=7 < 8
		{0x00, attributeFamilyIPV6, 0x12, 0x34, 1, 2, 3, 4},       // IPv6 len=8 < 20
		{0x00, 0x99, 0x12, 0x34, 1, 2, 3, 4, 5, 6, 7, 8},          // unknown family
	}
	for i, val := range malformed {
		a := &attribute{value: val}
		if got := a.xorAddr(transID); got != nil {
			t.Fatalf("case %d: xorAddr unexpectedly returned %+v", i, got)
		}
		if got := a.rawAddr(); got != nil {
			t.Fatalf("case %d: rawAddr unexpectedly returned %+v", i, got)
		}
	}
	var nilAttr *attribute
	if nilAttr.xorAddr(transID) != nil || nilAttr.rawAddr() != nil {
		t.Fatal("nil attribute must return nil")
	}

	// Oversized attribute (>20 bytes) must not panic in xorAddr.
	oversized := make([]byte, 32)
	oversized[1] = attributeFamilyIPv4
	binary.BigEndian.PutUint16(oversized[2:4], uint16(3478)^binary.BigEndian.Uint16(transID[:2]))
	ip4 := net.IPv4(203, 0, 113, 7).To4()
	for i := 0; i < 4; i++ {
		oversized[4+i] = ip4[i] ^ transID[i]
	}
	a4 := &attribute{value: oversized}
	got4 := a4.xorAddr(transID)
	if got4 == nil || got4.IP() != "203.0.113.7" || got4.Port() != 3478 {
		t.Fatalf("xorAddr IPv4 = %+v, want 203.0.113.7:3478", got4)
	}

	// Valid IPv6 xorAddr.
	ip6 := net.ParseIP("2001:db8::42").To16()
	v6 := make([]byte, 20)
	v6[1] = attributeFamilyIPV6
	binary.BigEndian.PutUint16(v6[2:4], uint16(54321)^binary.BigEndian.Uint16(transID[:2]))
	for i := 0; i < 16; i++ {
		v6[4+i] = ip6[i] ^ transID[i]
	}
	got6 := (&attribute{value: v6}).xorAddr(transID)
	if got6 == nil || got6.IP() != "2001:db8::42" || got6.Port() != 54321 {
		t.Fatalf("xorAddr IPv6 = %+v, want 2001:db8::42:54321", got6)
	}

	// Short transID for IPv6 must return nil cleanly.
	if got := (&attribute{value: v6}).xorAddr(transID[:4]); got != nil {
		t.Fatalf("xorAddr IPv6 with short transID = %+v, want nil", got)
	}

	// Valid IPv4 rawAddr without mutating attribute slice.
	raw4 := []byte{0x00, attributeFamilyIPv4, 0x0d, 0x96, 198, 51, 100, 9, 0xff, 0xff}
	aRaw := &attribute{value: raw4}
	gotRaw4 := aRaw.rawAddr()
	if gotRaw4 == nil || gotRaw4.IP() != "198.51.100.9" || gotRaw4.Port() != 3478 {
		t.Fatalf("rawAddr IPv4 = %+v, want 198.51.100.9:3478", gotRaw4)
	}
	if len(aRaw.value) != 10 {
		t.Fatalf("rawAddr mutated aRaw.value length to %d", len(aRaw.value))
	}
}

func TestPaddingDoesNotMutateCallerBackingArray(t *testing.T) {
	backing := []byte{'A', 'B', 0xEE, 0xFF, 0xCC, 0xDD}
	sub := backing[:2]
	padded := padding(sub)
	if !bytes.Equal(padded, []byte{'A', 'B', 0x00, 0x00}) {
		t.Fatalf("padded = %x, want 41420000", padded)
	}
	if backing[2] != 0xEE || backing[3] != 0xFF {
		t.Fatalf("padding mutated caller backing array: %x", backing)
	}
}

func TestNewPacketFromBytesRejectsMalformedAttributes(t *testing.T) {
	if _, err := newPacketFromBytes(make([]byte, 19)); err == nil {
		t.Fatal("expected error for <20 byte packet")
	}

	// Attribute claims length 100 when only 4 bytes remain.
	bad := make([]byte, 28)
	binary.BigEndian.PutUint16(bad[0:2], typeBindingResponse)
	binary.BigEndian.PutUint16(bad[2:4], 8)
	binary.BigEndian.PutUint16(bad[20:22], attributeMappedAddress)
	binary.BigEndian.PutUint16(bad[22:24], 100)
	if _, err := newPacketFromBytes(bad); err == nil {
		t.Fatal("expected format mismatch error for truncated attribute")
	}
}

func TestDiscoverAndBehaviorTestRejectWrongTypeAndMissingMappedAddr(t *testing.T) {
	// Spawn a local UDP server returning malformed/error STUN responses with matching transID.
	runMockServer := func(t *testing.T, replyType uint16, attrs []byte) string {
		t.Helper()
		pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = pc.Close() })
		go func() {
			buf := make([]byte, 1024)
			for {
				n, raddr, err := pc.ReadFrom(buf)
				if err != nil {
					return
				}
				if n < 20 {
					continue
				}
				resp := make([]byte, 20+len(attrs))
				binary.BigEndian.PutUint16(resp[0:2], replyType)
				binary.BigEndian.PutUint16(resp[2:4], uint16(len(attrs)))
				copy(resp[4:20], buf[4:20])
				copy(resp[20:], attrs)
				_, _ = pc.WriteTo(resp, raddr)
			}
		}()
		return pc.LocalAddr().String()
	}

	t.Run("error response packet type rejected", func(t *testing.T) {
		addr := runMockServer(t, typeBindingErrorResponse, nil)
		c := NewClient()
		c.SetServerAddr(addr)
		nat, host, err, _ := c.Discover()
		if err == nil || nat != NATError || host != nil {
			t.Fatalf("Discover on error response = (%v, %v, %v), want NATError + err", nat, host, err)
		}
		if _, err := c.BehaviorTest(); err == nil {
			t.Fatal("expected BehaviorTest error on BindingErrorResponse")
		}
	})

	t.Run("binding response missing mapped address does not panic", func(t *testing.T) {
		addr := runMockServer(t, typeBindingResponse, nil)
		c := NewClient()
		c.SetServerAddr(addr)
		nat, host, err, _ := c.Discover()
		if err == nil || nat != NATError || host != nil {
			t.Fatalf("Discover without mapped addr = (%v, %v, %v), want NATError + err", nat, host, err)
		}
		if _, err := c.BehaviorTest(); err == nil {
			t.Fatal("expected BehaviorTest error when mapped address is missing")
		}
	})
}

func TestValidateFollowupSTUNAddrBlocksPrivateTargets(t *testing.T) {
	publicPrimary := &net.UDPAddr{IP: net.ParseIP("198.51.100.1"), Port: 3478}
	loopbackPrimary := &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 3478}

	if err := validateFollowupSTUNAddr(publicPrimary, &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 3478}); err == nil {
		t.Fatal("expected loopback CHANGED-ADDRESS from public STUN server to be rejected")
	}
	if err := validateFollowupSTUNAddr(publicPrimary, &net.UDPAddr{IP: net.ParseIP("10.0.0.1"), Port: 3478}); err == nil {
		t.Fatal("expected RFC1918 CHANGED-ADDRESS from public STUN server to be rejected")
	}
	if err := validateFollowupSTUNAddr(publicPrimary, &net.UDPAddr{IP: net.ParseIP("198.51.100.2"), Port: 0}); err == nil {
		t.Fatal("expected port-0 CHANGED-ADDRESS to be rejected")
	}
	if err := validateFollowupSTUNAddr(publicPrimary, &net.UDPAddr{IP: net.ParseIP("198.51.100.2"), Port: 3479}); err != nil {
		t.Fatalf("expected valid public CHANGED-ADDRESS to be allowed, got %v", err)
	}
	if err := validateFollowupSTUNAddr(loopbackPrimary, &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 3479}); err != nil {
		t.Fatalf("expected loopback CHANGED-ADDRESS for loopback test server to be allowed, got %v", err)
	}
}
