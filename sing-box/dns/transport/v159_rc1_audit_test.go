package transport

import (
	"context"
	stdTLS "crypto/tls"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"sync/atomic"
	"testing"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	"golang.org/x/net/http2"
)

type halfOpenEOFConn struct {
	net.Conn
}

func (c *halfOpenEOFConn) Read(b []byte) (int, error)  { return 0, io.EOF }
func (c *halfOpenEOFConn) Write(b []byte) (int, error) { return len(b), nil }

type firstEOFTLSDialer struct {
	dials     atomic.Int32
	tlsConfig *stdTLS.Config
}

func (d *firstEOFTLSDialer) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	if d.dials.Add(1) == 1 {
		c1, c2 := net.Pipe()
		_ = c2.Close()
		return &halfOpenEOFConn{Conn: c1}, nil
	}
	dialer := &stdTLS.Dialer{
		Config: d.tlsConfig.Clone(),
	}
	return dialer.DialContext(ctx, network, destination.String())
}

func (d *firstEOFTLSDialer) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, net.ErrClosed
}

func TestV159HTTPSTransportRetriesOnceOnStaleEOF(t *testing.T) {
	server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, err := io.ReadAll(r.Body)
		if err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		var req mDNS.Msg
		if err := req.Unpack(body); err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		resp := new(mDNS.Msg)
		resp.SetReply(&req)
		resp.Answer = []mDNS.RR{
			&mDNS.A{
				Hdr: mDNS.RR_Header{Name: req.Question[0].Name, Rrtype: mDNS.TypeA, Class: mDNS.ClassINET, Ttl: 60},
				A:   net.ParseIP("93.184.216.34"),
			},
		}
		packed, err := resp.Pack()
		if err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", MimeType)
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(packed)
	}))
	server.EnableHTTP2 = true
	server.StartTLS()
	defer server.Close()

	parsedURL, err := url.Parse(server.URL + "/dns-query")
	if err != nil {
		t.Fatal(err)
	}
	dialer := &firstEOFTLSDialer{
		tlsConfig: &stdTLS.Config{
			InsecureSkipVerify: true,
			NextProtos:         []string{http2.NextProtoTLS},
		},
	}

	tr := NewHTTPSRaw(
		dns.NewTransportAdapter("https", "doh-retry-test", nil),
		logger.NOP(),
		dialer,
		parsedURL,
		make(http.Header),
		M.ParseSocksaddr(parsedURL.Host),
		nil,
	)
	defer tr.Reset()

	q := new(mDNS.Msg)
	q.SetQuestion("example.com.", mDNS.TypeA)
	resp, err := tr.Exchange(context.Background(), q)
	if err != nil {
		t.Fatalf("expected stale EOF 1-shot retry to succeed, got %v", err)
	}
	if resp == nil || len(resp.Answer) == 0 {
		t.Fatalf("expected valid DNS answer, got %+v", resp)
	}
	if dialer.dials.Load() < 2 {
		t.Fatalf("expected at least 2 dial attempts (stale drop + retry), got %d", dialer.dials.Load())
	}
}
