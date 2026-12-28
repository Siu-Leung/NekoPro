package ech

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/base64"
	"net"
	"testing"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
)

type stubDNSTransport struct {
	exchange func(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error)
}

func (s *stubDNSTransport) Start(adapter.StartStage, *adapter.Scope) error { return nil }
func (s *stubDNSTransport) Close() error                                   { return nil }
func (s *stubDNSTransport) Type() string                                   { return "stub" }
func (s *stubDNSTransport) Tag() string                                    { return "stub" }
func (s *stubDNSTransport) Dependencies() []string                         { return nil }
func (s *stubDNSTransport) Reset()                                         {}
func (s *stubDNSTransport) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	return s.exchange(ctx, message)
}
func (s *stubDNSTransport) ExchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(*mDNS.Msg, error)) {
	resp, err := s.Exchange(ctx, message)
	callback(resp, err)
}

func TestECHClientConfigNilGuards(t *testing.T) {
	// Nil tlsConfig must not panic.
	cfg := NewECHClientConfig("example.com", nil, nil)
	if cfg == nil || cfg.Config == nil || cfg.Config.ServerName != "example.com" {
		t.Fatalf("unexpected ECHClientConfig for nil tlsConfig: %+v", cfg)
	}

	// Nil receiver and nil conn must return error cleanly.
	var nilCfg *ECHClientConfig
	if _, err := nilCfg.Client(context.Background(), nil); err == nil {
		t.Fatal("expected error for nil ECHClientConfig")
	}
	if _, err := cfg.Client(context.Background(), nil); err == nil {
		t.Fatal("expected error for nil conn")
	}

	// DNS transport returning (nil, nil) must not panic.
	c1, s1 := net.Pipe()
	defer c1.Close()
	defer s1.Close()
	nilRespCfg := NewECHClientConfig("example.com", &tls.Config{}, &stubDNSTransport{
		exchange: func(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
			return nil, nil
		},
	})
	if tlsConn, err := nilRespCfg.Client(nil, c1); err != nil || tlsConn == nil {
		t.Fatalf("Client with nil DNS response = (%v, %v), want graceful fallback", tlsConn, err)
	}
}

func TestECHClientConfigParsesHTTPSRecord(t *testing.T) {
	wantECH := []byte{0x00, 0x04, 0xfe, 0x0d, 0xaa, 0xbb}
	b64 := base64.StdEncoding.EncodeToString(wantECH)

	tr := &stubDNSTransport{
		exchange: func(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
			resp := new(mDNS.Msg).SetReply(message)
			resp.Answer = []mDNS.RR{
				&mDNS.HTTPS{
					SVCB: mDNS.SVCB{
						Hdr: mDNS.RR_Header{
							Name:   mDNS.Fqdn("ech.example.com"),
							Rrtype: mDNS.TypeHTTPS,
							Class:  mDNS.ClassINET,
						},
						Priority: 1,
						Value: []mDNS.SVCBKeyValue{
							nil, // nil entry must be skipped safely
							&mDNS.SVCBECHConfig{ECH: wantECH},
						},
					},
				},
			}
			_ = b64
			return resp, nil
		},
	}

	c1, s1 := net.Pipe()
	defer c1.Close()
	defer s1.Close()

	cfg := NewECHClientConfig("ech.example.com", nil, tr)
	if _, err := cfg.Client(context.Background(), c1); err != nil {
		t.Fatalf("Client failed: %v", err)
	}
	if !bytes.Equal(cfg.Config.EncryptedClientHelloConfigList, wantECH) {
		t.Fatalf("ECH config list = %x, want %x", cfg.Config.EncryptedClientHelloConfigList, wantECH)
	}
}
