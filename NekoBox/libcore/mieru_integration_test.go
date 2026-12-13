package libcore

import (
	"bufio"
	"context"
	"fmt"
	"net"
	"testing"
	"time"

	"github.com/enfein/mieru/v3/apis/server"
	pb "github.com/enfein/mieru/v3/pkg/appctl/appctlpb"
	"google.golang.org/protobuf/proto"
)

type mieruLocalListeners struct {
	tcp net.Listener
	udp net.PacketConn
}

func (l mieruLocalListeners) Listen(context.Context, string, string) (net.Listener, error) {
	return l.tcp, nil
}
func (l mieruLocalListeners) ListenPacket(context.Context, string, string) (net.PacketConn, error) {
	return l.udp, nil
}

// Terminate the SOCKS request locally. No connection to the TEST-NET target
// is needed, and the HTTP status exercises libcore's real URL probe.
func serveMieruProbe(conn net.Conn) error {
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(8 * time.Second))
	if _, err := conn.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 80}); err != nil {
		return err
	}
	r := bufio.NewReader(conn)
	for {
		line, err := r.ReadString('\n')
		if err != nil {
			return err
		}
		if line == "\r\n" {
			break
		}
	}
	_, err := fmt.Fprint(conn, "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n")
	return err
}

func TestMieruEmbeddedURLProbe(t *testing.T) {
	tcp, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer tcp.Close()
	udp, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer udp.Close()
	l := mieruLocalListeners{tcp, udp}
	tcpPort := int32(tcp.Addr().(*net.TCPAddr).Port)
	udpPort := int32(udp.LocalAddr().(*net.UDPAddr).Port)
	s := server.NewServer()
	if err := s.Store(&server.ServerConfig{StreamListenerFactory: l, PacketListenerFactory: l, Config: &pb.ServerConfig{
		ListenIPAddress: proto.String("127.0.0.1"),
		PortBindings:    []*pb.PortBinding{{Port: &tcpPort, Protocol: pb.TransportProtocol_TCP.Enum()}, {Port: &udpPort, Protocol: pb.TransportProtocol_UDP.Enum()}},
		Users:           []*pb.User{{Name: proto.String("test"), Password: proto.String("testpw")}},
	}}); err != nil {
		t.Fatal(err)
	}
	if err := s.Start(); err != nil {
		t.Fatal(err)
	}
	defer s.Stop()
	for _, transport := range []string{"TCP", "UDP"} {
		port := tcpPort
		if transport == "UDP" {
			port = udpPort
		}
		for _, mode := range []string{"HANDSHAKE_STANDARD", "HANDSHAKE_NO_WAIT"} {
			if !t.Run(transport+"/"+mode, func(t *testing.T) {
				box, err := NewTestSingBoxInstance(fmt.Sprintf(`{"outbounds":[{"type":"mieru","tag":"proxy","server":"127.0.0.1","server_port":%d,"username":"test","password":"testpw","transport":"%s","multiplexing":"MULTIPLEXING_MIDDLE","handshake_mode":"%s"}]}`, port, transport, mode), nil)
				if err != nil {
					t.Fatal(err)
				}
				defer box.Close()
				if err = box.Start(); err != nil {
					t.Fatal(err)
				}
				// RTT probing makes two GETs. Our response requests a new connection.
				done := make(chan error, 2)
				go func() {
					for range 2 {
						c, _, err := s.Accept()
						if err != nil {
							done <- err
							return
						}
						go func() { done <- serveMieruProbe(c) }()
					}
				}()
				if _, err := UrlTest(box, "http://192.0.2.1/check", 15000); err != nil {
					t.Fatal(err)
				}
				for range 2 {
					if err := <-done; err != nil {
						t.Fatal(err)
					}
				}
			}) {
				return
			}
		}
	}
}
