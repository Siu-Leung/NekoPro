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

func ResolveSocketByProcSearch(network string, source, _ netip.AddrPort) int32 {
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

	if addr.Is4() {
		v4Bytes := addr.As4()
		exact4 := formatProcAddr(v4Bytes[:], port)
		var wild4 string
		if allowWildcard {
			wild4 = formatProcAddr([]byte{0, 0, 0, 0}, port)
		}
		uid4, wildUID4 := searchProcFile(filepath.Join(procNetRoot, proto), exact4, wild4)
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
		uid6, wildUID6 := searchProcFile(filepath.Join(procNetRoot, proto+"6"), exact6, wild6)
		if uid6 >= 0 {
			return uid6
		}
		if wildUID4 >= 0 {
			return wildUID4
		}
		if wildUID6 >= 0 {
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
	uid6, wildUID6 := searchProcFile(filepath.Join(procNetRoot, proto+"6"), exact6, wild6)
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

func searchProcFile(path, exactLocal, wildcardLocal string) (exactUID, wildcardUID int32) {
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
	localIdx, uidIdx := parseHeaderIndices(scanner.Text())
	if localIdx < 0 || uidIdx < 0 {
		return -1, -1
	}

	for scanner.Scan() {
		fields := strings.Fields(scanner.Text())
		if len(fields) <= localIdx || len(fields) <= uidIdx {
			continue
		}
		candidate := fields[localIdx]
		if strings.EqualFold(exactLocal, candidate) {
			if uid, convErr := strconv.Atoi(fields[uidIdx]); convErr == nil {
				return int32(uid), wildcardUID
			}
		}
		if wildcardLocal != "" && wildcardUID < 0 && strings.EqualFold(wildcardLocal, candidate) {
			if uid, convErr := strconv.Atoi(fields[uidIdx]); convErr == nil {
				wildcardUID = int32(uid)
			}
		}
	}
	return -1, wildcardUID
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
