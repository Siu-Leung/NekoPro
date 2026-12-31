package ech

import (
	"context"
	"crypto/tls"
	"encoding/base64"
	"log"
	"net"
	"net/netip"
	"os"
	"reflect"
	"strings"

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
	// Go's crypto/tls rejects EncryptedClientHelloConfigList when TLS 1.3 is disabled.
	if s.Config.MaxVersion != 0 && s.Config.MaxVersion < tls.VersionTLS13 {
		return nil
	}
	cleanDomain := strings.TrimSpace(strings.TrimSuffix(strings.Trim(s.domain, "[]"), "."))
	if cleanDomain == "" {
		return os.ErrInvalid
	}
	if _, ipErr := netip.ParseAddr(cleanDomain); ipErr == nil {
		return nil
	}
	if ctx == nil {
		ctx = context.Background()
	}
	expectedName := mDNS.CanonicalName(cleanDomain)
	queryID := mDNS.Id()
	if queryID == 0 {
		queryID = 1
	}
	message := &mDNS.Msg{
		MsgHdr: mDNS.MsgHdr{
			Id:               queryID,
			RecursionDesired: true,
		},
		Question: []mDNS.Question{
			{
				Name:   expectedName,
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
	if !response.Response || response.Id != queryID {
		return exceptions.New("fetch ECH config list: mismatched DNS response header")
	}
	if response.Rcode != mDNS.RcodeSuccess {
		return exceptions.Cause(dns.RcodeError(response.Rcode), "fetch ECH config list")
	}
	// Follow bounded CNAME chain in Answer so CDN-aliased domains (Cloudflare, Fastly, etc.)
	// match HTTPS records published at their canonical target name.
	canonicalName := expectedName
	visitedNames := map[string]struct{}{expectedName: {}}
	for hop := 0; hop < 8; hop++ {
		nextName := ""
		for _, rr := range response.Answer {
			cname, ok := rr.(*mDNS.CNAME)
			if !ok || cname == nil {
				continue
			}
			if mDNS.CanonicalName(cname.Header().Name) == canonicalName {
				target := mDNS.CanonicalName(cname.Target)
				if _, seen := visitedNames[target]; !seen {
					nextName = target
					visitedNames[target] = struct{}{}
				}
				break
			}
		}
		if nextName == "" {
			break
		}
		canonicalName = nextName
	}
	var bestPriority uint16
	var bestECH []byte
	for _, rr := range response.Answer {
		resource, ok := rr.(*mDNS.HTTPS)
		if !ok || resource == nil {
			continue
		}
		// RFC 9460 §2.4.2: Priority == 0 is AliasMode and must not carry ServiceMode SvcParams (ech).
		if resource.Priority == 0 {
			continue
		}
		rrName := mDNS.CanonicalName(resource.Header().Name)
		if rrName != expectedName && rrName != canonicalName {
			continue
		}
		if len(bestECH) > 0 && resource.Priority >= bestPriority {
			continue
		}
		for _, value := range resource.Value {
			if value == nil {
				continue
			}
			if value.Key().String() == "ech" {
				echConfigList, decodeErr := base64.StdEncoding.DecodeString(value.String())
				if decodeErr == nil && len(echConfigList) > 0 {
					bestPriority = resource.Priority
					bestECH = echConfigList
					break
				}
			}
		}
	}
	if len(bestECH) > 0 {
		s.Config.EncryptedClientHelloConfigList = bestECH
		if s.Config.MinVersion < tls.VersionTLS13 {
			s.Config.MinVersion = tls.VersionTLS13
		}
	}
	return nil
}
