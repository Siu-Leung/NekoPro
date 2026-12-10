package dns

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sync/atomic"
	"testing"
	"time"

	"github.com/metacubex/mihomo/component/resolver"
	C "github.com/metacubex/mihomo/constant"
	D "github.com/miekg/dns"
)

type stubDNSClient struct {
	exchange func(ctx context.Context, m *D.Msg) (*D.Msg, error)
}

func (s *stubDNSClient) ExchangeContext(ctx context.Context, m *D.Msg) (*D.Msg, error) {
	return s.exchange(ctx, m)
}

func (s *stubDNSClient) Address() string { return "stub://test" }
func (s *stubDNSClient) ResetConnection() {}

func newTestResolverWithClient(c dnsClient, ipv6Timeout time.Duration) *Resolver {
	return &Resolver{
		ipv6:        true,
		ipv6Timeout: ipv6Timeout,
		main:        []dnsClient{c},
		cache:       Config{}.newCache(),
	}
}

func TestLookupIPWaitsForIPv6WhenIPv4FailsOrEmpty(t *testing.T) {
	wantV6 := netip.MustParseAddr("2001:db8::42")
	client := &stubDNSClient{
		exchange: func(ctx context.Context, m *D.Msg) (*D.Msg, error) {
			resp := &D.Msg{}
			resp.SetReply(m)
			q := m.Question[0]
			switch q.Qtype {
			case D.TypeA:
				// Empty A answer (IPv6-only host).
				return resp, nil
			case D.TypeAAAA:
				// Slower than ipv6Timeout (30ms) to trigger the old waitIPv6 bug.
				select {
				case <-time.After(100 * time.Millisecond):
				case <-ctx.Done():
					return nil, ctx.Err()
				}
				rr := &D.AAAA{
					Hdr:  D.RR_Header{Name: q.Name, Rrtype: D.TypeAAAA, Class: D.ClassINET, Ttl: 60},
					AAAA: net.ParseIP(wantV6.String()),
				}
				resp.Answer = append(resp.Answer, rr)
				return resp, nil
			}
			return resp, nil
		},
	}

	r := newTestResolverWithClient(client, 30*time.Millisecond)
	ips, err := r.LookupIP(context.Background(), "ipv6-only.example")
	if err != nil {
		t.Fatalf("LookupIP err = %v, want nil", err)
	}
	if len(ips) != 1 || ips[0] != wantV6 {
		t.Fatalf("LookupIP = %v, want [%v]", ips, wantV6)
	}
}

func TestLookupIPReturnsIPv4EarlyWhenIPv6Slow(t *testing.T) {
	wantV4 := netip.MustParseAddr("198.51.100.10")
	client := &stubDNSClient{
		exchange: func(ctx context.Context, m *D.Msg) (*D.Msg, error) {
			resp := &D.Msg{}
			resp.SetReply(m)
			q := m.Question[0]
			switch q.Qtype {
			case D.TypeA:
				rr := &D.A{
					Hdr: D.RR_Header{Name: q.Name, Rrtype: D.TypeA, Class: D.ClassINET, Ttl: 60},
					A:   net.ParseIP(wantV4.String()).To4(),
				}
				resp.Answer = append(resp.Answer, rr)
				return resp, nil
			case D.TypeAAAA:
				select {
				case <-time.After(500 * time.Millisecond):
				case <-ctx.Done():
					return nil, ctx.Err()
				}
				return resp, nil
			}
			return resp, nil
		},
	}

	r := newTestResolverWithClient(client, 30*time.Millisecond)
	start := time.Now()
	ips, err := r.LookupIP(context.Background(), "fast-v4.example")
	elapsed := time.Since(start)
	if err != nil {
		t.Fatalf("LookupIP err = %v, want nil", err)
	}
	if len(ips) != 1 || ips[0] != wantV4 {
		t.Fatalf("LookupIP = %v, want [%v]", ips, wantV4)
	}
	if elapsed >= 300*time.Millisecond {
		t.Fatalf("LookupIP took %v, expected early return after ipv6Timeout", elapsed)
	}
}

func TestLookupIPBothEmptyReturnsErrIPNotFound(t *testing.T) {
	client := &stubDNSClient{
		exchange: func(ctx context.Context, m *D.Msg) (*D.Msg, error) {
			resp := &D.Msg{}
			resp.SetReply(m)
			return resp, nil
		},
	}

	r := newTestResolverWithClient(client, 20*time.Millisecond)
	ips, err := r.LookupIP(context.Background(), "nxdomain.example")
	if !errors.Is(err, resolver.ErrIPNotFound) {
		t.Fatalf("LookupIP = (%v, %v), want ErrIPNotFound", ips, err)
	}
}

func TestExchangeContextSkipsDetachedRefreshOnCancel(t *testing.T) {
	t.Run("canceled in-flight query does not spawn detached refresh", func(t *testing.T) {
		var calls atomic.Int32
		started := make(chan struct{}, 1)
		release := make(chan struct{})
		client := &stubDNSClient{
			exchange: func(ctx context.Context, m *D.Msg) (*D.Msg, error) {
				calls.Add(1)
				select {
				case started <- struct{}{}:
				default:
				}
				select {
				case <-release:
					resp := &D.Msg{}
					resp.SetReply(m)
					return resp, nil
				case <-ctx.Done():
					return nil, ctx.Err()
				}
			},
		}

		r := newTestResolverWithClient(client, 50*time.Millisecond)
		ctx, cancel := context.WithCancel(context.Background())
		q := &D.Msg{}
		q.SetQuestion("cancel-test.example.", D.TypeA)

		done := make(chan error, 1)
		go func() {
			_, err := r.ExchangeContext(ctx, q)
			done <- err
		}()

		<-started
		cancel()

		if err := <-done; !errors.Is(err, context.Canceled) {
			t.Fatalf("ExchangeContext err = %v, want context.Canceled", err)
		}

		// Finish the initial in-flight singleflight call so any detached refresh would make a 2nd call.
		close(release)
		time.Sleep(80 * time.Millisecond)

		if got := calls.Load(); got != 1 {
			t.Fatalf("expected 1 upstream call (no detached refresh after cancel), got %d", got)
		}
	})

	t.Run("stale cache hit with canceled ctx skips detached refresh", func(t *testing.T) {
		var calls atomic.Int32
		client := &stubDNSClient{
			exchange: func(ctx context.Context, m *D.Msg) (*D.Msg, error) {
				calls.Add(1)
				resp := &D.Msg{}
				resp.SetReply(m)
				return resp, nil
			},
		}

		r := newTestResolverWithClient(client, 50*time.Millisecond)
		q := &D.Msg{}
		q.SetQuestion("stale-cancel.example.", D.TypeA)
		cached := &D.Msg{}
		cached.SetReply(q)
		cached.Answer = append(cached.Answer, &D.A{
			Hdr: D.RR_Header{Name: q.Question[0].Name, Rrtype: D.TypeA, Class: D.ClassINET, Ttl: 1},
			A:   net.ParseIP("198.51.100.1").To4(),
		})
		// Store already-expired entry in stale-enabled LRU cache.
		r.cache.SetWithExpire(q.Question[0].String(), cached, time.Now().Add(-time.Minute))

		ctx, cancel := context.WithCancel(context.Background())
		cancel()

		msg, err := r.ExchangeContext(ctx, q)
		if err != nil || msg == nil {
			t.Fatalf("ExchangeContext stale hit = (%v, %v), want cached msg", msg, err)
		}
		time.Sleep(80 * time.Millisecond)
		if got := calls.Load(); got != 0 {
			t.Fatalf("expected 0 detached refresh calls for canceled ctx, got %d", got)
		}
	})
}

func TestDefaultParseNameServerDoHDefaultPathAndH3(t *testing.T) {
	testCases := []struct {
		name         string
		input        string
		wantNet      string
		wantAddr     string
		wantH3Param  string
		wantPreferH3 bool
	}{
		{
			name:     "https empty path defaults to /dns-query",
			input:    "https://1.1.1.1",
			wantNet:  "https",
			wantAddr: "https://1.1.1.1:443/dns-query",
		},
		{
			name:     "http empty path defaults to /dns-query",
			input:    "http://1.1.1.1",
			wantNet:  "https",
			wantAddr: "http://1.1.1.1:80/dns-query",
		},
		{
			name:         "h3 empty path defaults to /dns-query and forces h3",
			input:        "h3://dns.google",
			wantNet:      "https",
			wantAddr:     "https://dns.google:443/dns-query",
			wantH3Param:  "true",
			wantPreferH3: true,
		},
		{
			name:         "h3 custom path and port preserved",
			input:        "h3://dns.google:8443/custom-query?k=v",
			wantNet:      "https",
			wantAddr:     "https://dns.google:8443/custom-query?k=v",
			wantH3Param:  "true",
			wantPreferH3: true,
		},
	}

	for _, tc := range testCases {
		t.Run(tc.name, func(t *testing.T) {
			nss, err := defaultParseNameServer([]string{tc.input})
			if err != nil {
				t.Fatalf("defaultParseNameServer(%q): %v", tc.input, err)
			}
			if len(nss) != 1 {
				t.Fatalf("len(nss) = %d, want 1", len(nss))
			}
			ns := nss[0]
			if ns.Net != tc.wantNet {
				t.Fatalf("ns.Net = %q, want %q", ns.Net, tc.wantNet)
			}
			if ns.Addr != tc.wantAddr {
				t.Fatalf("ns.Addr = %q, want %q", ns.Addr, tc.wantAddr)
			}
			if ns.Params["h3"] != tc.wantH3Param {
				t.Fatalf("ns.Params[h3] = %q, want %q", ns.Params["h3"], tc.wantH3Param)
			}
			if ns.PreferH3 != tc.wantPreferH3 {
				t.Fatalf("ns.PreferH3 = %v, want %v", ns.PreferH3, tc.wantPreferH3)
			}

			if tc.wantH3Param == "true" {
				doh := newDoHClient(ns.Addr, nil, ns.PreferH3, ns.Params, nil, ns.ProxyName).(*dnsOverHTTPS)
				t.Cleanup(func() { _ = doh.Close() })
				if len(doh.httpVersions) != 1 || doh.httpVersions[0] != C.HTTPVersion3 {
					t.Fatalf("doh.httpVersions = %v, want [HTTPVersion3]", doh.httpVersions)
				}
			}
		})
	}
}
