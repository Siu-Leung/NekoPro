package ech

import (
	"context"
	"crypto/tls"
	"encoding/base64"
	"log"
	"net"
	"os"
	"reflect"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing/common/exceptions"
)

type ECHClientConfig struct {
	*tls.Config
	domain            string
	localDnsTransport adapter.DNSTransport
}

func isNilDNSTransport(tr adapter.DNSTransport) bool {
	if tr == nil {
		return true
	}
	rv := reflect.ValueOf(tr)
	switch rv.Kind() {
	case reflect.Ptr, reflect.Interface, reflect.Map, reflect.Slice, reflect.Chan, reflect.Func:
		return rv.IsNil()
	default:
		return false
	}
}

func NewECHClientConfig(domain string, tlsConfig *tls.Config, localDnsTransport adapter.DNSTransport) *ECHClientConfig {
	var config *tls.Config
	if tlsConfig != nil {
		config = tlsConfig.Clone()
	} else {
		config = &tls.Config{}
	}
	config.ServerName = domain
	if isNilDNSTransport(localDnsTransport) {
		localDnsTransport = nil
	}
	return &ECHClientConfig{
		Config:            config,
		domain:            domain,
		localDnsTransport: localDnsTransport,
	}
}

func (s *ECHClientConfig) Client(ctx context.Context, conn net.Conn) (*tls.Conn, error) {
	if s == nil || conn == nil {
		return nil, os.ErrInvalid
	}
	if s.Config == nil {
		s.Config = &tls.Config{ServerName: s.domain}
	}
	if ctx == nil {
		ctx = context.Background()
	}
	err := s.fetchEchKeys(ctx, conn)
	if err != nil {
		// allow empty ech keys
		log.Println("fetchEchKeys:", err)
	}
	return tls.Client(conn, s.Config), nil
}

func (s *ECHClientConfig) fetchEchKeys(ctx context.Context, conn net.Conn) error {
	if s == nil || s.Config == nil || s.domain == "" {
		return os.ErrInvalid
	}
	if ctx == nil {
		ctx = context.Background()
	}
	message := &mDNS.Msg{
		MsgHdr: mDNS.MsgHdr{
			RecursionDesired: true,
		},
		Question: []mDNS.Question{
			{
				Name:   mDNS.Fqdn(s.domain),
				Qtype:  mDNS.TypeHTTPS,
				Qclass: mDNS.ClassINET,
			},
		},
	}
	message.SetEdns0(1232, false)
	if isNilDNSTransport(s.localDnsTransport) {
		return os.ErrInvalid
	}
	response, err := s.localDnsTransport.Exchange(ctx, message)
	if err != nil {
		return exceptions.Cause(err, "fetch ECH config list")
	}
	if response == nil {
		return exceptions.New("fetch ECH config list: nil response")
	}
	if response.Rcode != mDNS.RcodeSuccess {
		return exceptions.Cause(dns.RcodeError(response.Rcode), "fetch ECH config list")
	}
	for _, rr := range response.Answer {
		switch resource := rr.(type) {
		case *mDNS.HTTPS:
			if resource == nil {
				continue
			}
			for _, value := range resource.Value {
				if value == nil {
					continue
				}
				if value.Key().String() == "ech" {
					echConfigList, err := base64.StdEncoding.DecodeString(value.String())
					if err == nil && len(echConfigList) > 0 {
						s.Config.EncryptedClientHelloConfigList = echConfigList
					}
				}
			}
		}
	}
	return nil
}
