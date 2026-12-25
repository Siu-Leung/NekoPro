package procfs

import (
	"bufio"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"unsafe"

	N "github.com/sagernet/sing/common/network"
)

var (
	netIndexOfLocal = -1
	netIndexOfUid   = -1
	nativeEndian    binary.ByteOrder
	procNetRoot     = "/proc/net"
)

func init() {
	var x uint32 = 0x01020304
	if *(*byte)(unsafe.Pointer(&x)) == 0x01 {
		nativeEndian = binary.BigEndian
	} else {
		nativeEndian = binary.LittleEndian
	}
}

func ResolveSocketByProcSearch(network string, source, destination netip.AddrPort) int32 {
	if !source.IsValid() {
		return -1
	}
	isTCP := network == N.NetworkTCP
	proto := "udp"
	if isTCP {
		proto = "tcp"
	}
	allowWildcard := !isTCP

	addr := source.Addr().Unmap()
	port := source.Port()
	// The kernel records rem_address in the address family of the table: 4 bytes
	// in tcp/udp, 16 bytes (IPv4-mapped for dual-stack sockets) in tcp6/udp6.
	var remoteHex, remote6Hex string
	remoteSpecified := destination.IsValid() && destination.Port() != 0
	if remoteSpecified {
		dest := destination.Addr().Unmap()
		b16 := dest.As16()
		remote6Hex = formatProcAddr(b16[:], destination.Port())
		if dest.Is4() {
			b := dest.As4()
			remoteHex = formatProcAddr(b[:], destination.Port())
		} else {
			remoteHex = remote6Hex
		}
	}

	if addr.Is4() {
		v4Bytes := addr.As4()
		exact4 := formatProcAddr(v4Bytes[:], port)
		var wild4 string
		if allowWildcard {
			wild4 = formatProcAddr([]byte{0, 0, 0, 0}, port)
		}
		uid4, wildUID4 := searchProcFile(filepath.Join(procNetRoot, proto), exact4, wild4, remoteHex, isTCP)
		if uid4 >= 0 {
			return uid4
		}

		// Dual-stack AF_INET6 sockets on Android (Java/OkHttp/Cronet) appear in
		// /proc/net/{tcp6,udp6} as IPv4-mapped IPv6 addresses (::ffff:a.b.c.d),
		// or for unconnected dual-stack UDP sockets as [::]:port.
		v4In6 := addr.As16()
		exact6 := formatProcAddr(v4In6[:], port)
		var wild6 string
		if allowWildcard {
			var zero16 [16]byte
			wild6 = formatProcAddr(zero16[:], port)
		}
		uid6, wildUID6 := searchProcFile(filepath.Join(procNetRoot, proto+"6"), exact6, wild6, remote6Hex, isTCP)
		if uid6 >= 0 {
			return uid6
		}
		if wildUID4 >= 0 && (wildUID6 < 0 || wildUID4 == wildUID6) {
			return wildUID4
		}
		if wildUID6 >= 0 && (wildUID4 < 0 || wildUID4 == wildUID6) {
			return wildUID6
		}
		return -1
	}

	v6Bytes := addr.As16()
	exact6 := formatProcAddr(v6Bytes[:], port)
	var wild6 string
	if allowWildcard {
		var zero16 [16]byte
		wild6 = formatProcAddr(zero16[:], port)
	}
	uid6, wildUID6 := searchProcFile(filepath.Join(procNetRoot, proto+"6"), exact6, wild6, remote6Hex, isTCP)
	if uid6 >= 0 {
		return uid6
	}
	return wildUID6
}

func formatProcAddr(ip []byte, port uint16) string {
	var portBytes [2]byte
	binary.BigEndian.PutUint16(portBytes[:], port)
	return fmt.Sprintf("%s:%s", hex.EncodeToString(nativeEndianIP(ip)), hex.EncodeToString(portBytes[:]))
}

func parseHeaderIndices(header string) (localIdx, uidIdx int) {
	localIdx = netIndexOfLocal
	uidIdx = netIndexOfUid
	columns := strings.Fields(header)
	if len(columns) == 0 {
		return localIdx, uidIdx
	}
	var (
		txQueue, rxQueue, tr, tmWhen bool
		parsedLocal                  = -1
		parsedUID                    = -1
	)
	for idx, col := range columns {
		offset := 0
		if txQueue && rxQueue {
			offset--
		}
		if tr && tmWhen {
			offset--
		}
		switch col {
		case "tx_queue":
			txQueue = true
		case "rx_queue":
			rxQueue = true
		case "tr":
			tr = true
		case "tm->when":
			tmWhen = true
		case "local_address":
			parsedLocal = idx + offset
		case "uid":
			parsedUID = idx + offset
		}
	}
	if parsedLocal >= 0 && parsedUID >= 0 {
		return parsedLocal, parsedUID
	}
	return localIdx, uidIdx
}

func parseHeaderIndicesFull(header string) (localIdx, uidIdx, remIdx, stateIdx int) {
	localIdx, uidIdx = parseHeaderIndices(header)
	remIdx, stateIdx = 2, 3
	columns := strings.Fields(header)
	var txQueue, rxQueue, tr, tmWhen bool
	parsedRem, parsedState := -1, -1
	for idx, col := range columns {
		offset := 0
		if txQueue && rxQueue {
			offset--
		}
		if tr && tmWhen {
			offset--
		}
		switch col {
		case "tx_queue":
			txQueue = true
		case "rx_queue":
			rxQueue = true
		case "tr":
			tr = true
		case "tm->when":
			tmWhen = true
		case "rem_address":
			parsedRem = idx + offset
		case "st":
			parsedState = idx + offset
		}
	}
	if parsedRem >= 0 {
		remIdx = parsedRem
	}
	if parsedState >= 0 {
		stateIdx = parsedState
	}
	return
}

func searchProcFile(path, exactLocal, wildcardLocal, remoteHex string, isTCP bool) (exactUID, wildcardUID int32) {
	exactUID = -1
	wildcardUID = -1

	file, err := os.Open(path)
	if err != nil {
		return -1, -1
	}
	defer file.Close()

	scanner := bufio.NewScanner(file)
	if !scanner.Scan() {
		return -1, -1
	}
	localIdx, uidIdx, remIdx, stateIdx := parseHeaderIndicesFull(scanner.Text())
	if localIdx < 0 || uidIdx < 0 {
		return -1, -1
	}
	maxIdx := localIdx
	if uidIdx > maxIdx {
		maxIdx = uidIdx
	}
	if remIdx > maxIdx {
		maxIdx = remIdx
	}
	if stateIdx > maxIdx {
		maxIdx = stateIdx
	}

	exactSet := make(map[int32]struct{})
	wildSet := make(map[int32]struct{})

	for scanner.Scan() {
		fields := strings.Fields(scanner.Text())
		if len(fields) <= maxIdx {
			continue
		}
		state := strings.ToUpper(fields[stateIdx])
		if isTCP && (state == "06" || state == "07" || state == "0A") {
			// Skip TIME_WAIT, CLOSE and LISTEN sockets — never live outbound flows.
			continue
		}
		// Accept wildcard rem_address (unconnected UDP or older fixtures); when a
		// concrete remote endpoint is recorded, it must match the flow's destination.
		remMatch := true
		if remoteHex != "" {
			remCandidate := strings.ToUpper(fields[remIdx])
			wantRemote := strings.ToUpper(remoteHex)
			// Accept exact match, or wildcard/unspecified remote (unconnected UDP).
			remMatch = remCandidate == wantRemote
			if !remMatch {
				if idxColon := strings.Index(remCandidate, ":"); idxColon > 0 && strings.HasSuffix(remCandidate[idxColon:], ":0000") {
					remMatch = isAllZeroHex(remCandidate[:idxColon])
				}
			}
		}
		if !remMatch {
			continue
		}
		candidate := strings.ToUpper(fields[localIdx])
		uid, convErr := strconv.Atoi(fields[uidIdx])
		if convErr != nil || uid < 0 {
			continue
		}
		if exactLocal != "" && candidate == strings.ToUpper(exactLocal) {
			exactSet[int32(uid)] = struct{}{}
		} else if wildcardLocal != "" && candidate == strings.ToUpper(wildcardLocal) {
			wildSet[int32(uid)] = struct{}{}
		}
	}
	if len(exactSet) == 1 {
		for uid := range exactSet {
			exactUID = uid
		}
		return exactUID, -1
	}
	if len(exactSet) == 0 && len(wildSet) == 1 {
		for uid := range wildSet {
			wildcardUID = uid
		}
		return -1, wildcardUID
	}
	// Ambiguous (>1 distinct UIDs sharing the same local port): refuse to guess.
	return -1, -1
}

func isAllZeroHex(s string) bool {
	if s == "" {
		return false
	}
	for _, c := range s {
		if c != '0' {
			return false
		}
	}
	return true
}

func nativeEndianIP(ip net.IP) []byte {
	result := make([]byte, len(ip))

	for i := 0; i < len(ip); i += 4 {
		value := binary.BigEndian.Uint32(ip[i:])

		nativeEndian.PutUint32(result[i:], value)
	}

	return result
}

func init() {
	file, err := os.Open("/proc/net/tcp")
	if err != nil {
		return
	}
	defer file.Close()

	scanner := bufio.NewScanner(file)
	if !scanner.Scan() {
		return
	}
	netIndexOfLocal, netIndexOfUid = parseHeaderIndices(scanner.Text())
}
