package mieru

import (
	"context"
	"net"
	"testing"
	"time"

	"github.com/enfein/mieru/v3/apis/server"
	pb "github.com/enfein/mieru/v3/pkg/appctl/appctlpb"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
	"google.golang.org/protobuf/proto"
)

type localListener struct{ net.Listener }

func (l localListener) Listen(context.Context, string, string) (net.Listener, error) {
	return l.Listener, nil
}

func TestMieruLoopback(t *testing.T) {
	for _, host := range []string{"127.0.0.1", "::1"} {
		t.Run(host, func(t *testing.T) {
			ln, err := net.Listen("tcp", net.JoinHostPort(host, "0"))
			if err != nil {
				if host == "::1" {
					t.Skip(err)
				}
				t.Fatal(err)
			}
			defer ln.Close()
			port := ln.Addr().(*net.TCPAddr).Port
			s := server.NewServer()
			if err := s.Store(&server.ServerConfig{StreamListenerFactory: localListener{ln}, Config: &pb.ServerConfig{
				ListenIPAddress: proto.String(host),
				PortBindings:    []*pb.PortBinding{{Port: proto.Int32(int32(port)), Protocol: pb.TransportProtocol_TCP.Enum()}},
				Users:           []*pb.User{{Name: proto.String("user"), Password: proto.String("password")}},
			}}); err != nil {
				t.Fatal(err)
			}
			if err := s.Start(); err != nil {
				t.Fatal(err)
			}
			defer s.Stop()
			ctx := service.ContextWithDefaultRegistry(context.Background())
			a, err := NewOutbound(ctx, nil, log.NewNOPFactory().Logger(), "local", option.MieruOutboundOptions{
				ServerOptions: option.ServerOptions{Server: host, ServerPort: uint16(port)}, Transport: "TCP", UserName: "user", Password: "password",
			})
			if err != nil {
				t.Fatal(err)
			}
			out := a.(*Outbound)
			defer out.Close()
			first, err := out.pool.Acquire(ctx)
			if err != nil {
				t.Fatal(err)
			}
			first.Release()
			for attempt := 0; attempt < 2; attempt++ {
				if attempt == 1 {
					out.InterfaceUpdated(ctx)
					out.InterfaceUpdated(ctx)
				}
				done := make(chan error, 1)
				go func() {
					c, _, err := s.Accept()
					if err == nil {
						defer c.Close()
						// Reply to CONNECT locally without dialing the requested destination.
						_, err = c.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 80})
					}
					done <- err
				}()
				c, err := out.DialContext(ctx, "tcp", M.ParseSocksaddrHostPort("192.0.2.1", 443))
				if err != nil {
					t.Fatal(err)
				}
				c.Close()
				current, err := out.pool.Acquire(ctx)
				if err != nil {
					t.Fatal(err)
				}
				current.Release()
				if attempt == 1 && first.Proxy() == current.Proxy() {
					t.Fatal("reset reused old Mieru client")
				}
				select {
				case err := <-done:
					if err != nil {
						t.Fatal(err)
					}
				case <-time.After(3 * time.Second):
					t.Fatal("server did not complete handshake")
				}
			}
		})
	}
}
