package mieru

import (
	"context"
	"errors"
	"fmt"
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
	for _, mode := range []string{"HANDSHAKE_STANDARD", "HANDSHAKE_NO_WAIT"} {
		for _, host := range []string{"127.0.0.1", "::1"} {
			t.Run(mode+"/"+host, func(t *testing.T) {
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
					HandshakeMode: mode, ServerOptions: option.ServerOptions{Server: host, ServerPort: uint16(port)}, Transport: "TCP", UserName: "user", Password: "password",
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
				dest := M.ParseSocksaddrHostPort("192.0.2.1", 443)
				if mode == "HANDSHAKE_STANDARD" {
					// Stall after a partial response. The peer must observe stream closure
					// before the ten-second upstream timeout, not just caller detachment.
					dialCtx, cancel := context.WithTimeout(ctx, 4*time.Second)
					defer cancel()
					done := make(chan error, 1)
					go func() {
						conn, e := out.DialContext(dialCtx, "tcp", dest)
						if conn != nil {
							conn.Close()
						}
						done <- e
					}()
					accepted := make(chan error, 1)
					go func() {
						conn, _, e := s.Accept()
						if e == nil {
							defer conn.Close()
							_, e = conn.Write([]byte{5})
							if e == nil {
								cancel()
								_, e = conn.Read(make([]byte, 1))
								if e != nil {
									e = nil
								} else {
									e = fmt.Errorf("unexpected stream data")
								}
							}
						}
						accepted <- e
					}()
					select {
					case e := <-accepted:
						if e != nil {
							t.Fatal(e)
						}
					case <-time.After(3 * time.Second):
						t.Fatal("peer still waiting on cancelled session")
					}
					if e := <-done; !errors.Is(e, context.Canceled) {
						t.Fatalf("dial did not cancel: %v", e)
					}
				}
				for attempt := 0; attempt < 4; attempt++ {
					if attempt > 0 {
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
					if mode == "HANDSHAKE_NO_WAIT" {
						_ = c.SetDeadline(time.Now().Add(3 * time.Second))
						if _, err = c.Write([]byte("hello")); err != nil {
							t.Fatal(err)
						}
					}
					c.Close()
					current, err := out.pool.Acquire(ctx)
					if err != nil {
						t.Fatal(err)
					}
					current.Release()
					if attempt > 0 && first.Proxy() == current.Proxy() {
						t.Fatal("reset reused old Mieru client")
					}
					first = current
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
}
