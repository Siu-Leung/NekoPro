package dns

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"net/url"
	"sync/atomic"
	"testing"

	"github.com/metacubex/mihomo/component/trie"
	D "github.com/miekg/dns"
)

type trackingClosableClient struct {
	closed atomic.Int32
}

func (c *trackingClosableClient) ExchangeContext(_ context.Context, _ *D.Msg) (*D.Msg, error) {
	return nil, errors.New("not implemented")
}

func (c *trackingClosableClient) Address() string { return "tracking://test" }
func (c *trackingClosableClient) ResetConnection() {}
func (c *trackingClosableClient) Close() error {
	c.closed.Add(1)
	return nil
}

func TestResolverCloseUnwrapsWrappersAndClosesPolicies(t *testing.T) {
	rawMain := &trackingClosableClient{}
	wrappedMain := clientWithDisableTypes{
		dnsClient: clientWithEdns0Subnet{
			dnsClient: rawMain,
			ecsPrefix: netip.MustParsePrefix("1.2.3.0/24"),
		},
		disableTypes: map[uint16]struct{}{D.TypeAAAA: {}},
	}

	rawPolicy := &trackingClosableClient{}
	wrappedPolicy := clientWithDisableTypes{
		dnsClient:    rawPolicy,
		disableTypes: map[uint16]struct{}{D.TypeA: {}},
	}

	domainTrie := trie.New[[]dnsClient]()
	if err := domainTrie.Insert("example.com", []dnsClient{wrappedPolicy, wrappedMain}); err != nil {
		t.Fatalf("trie insert failed: %v", err)
	}

	r := &Resolver{
		main:   []dnsClient{wrappedMain},
		policy: []dnsPolicy{domainTriePolicy{DomainTrie: domainTrie}},
	}
	if err := r.Close(); err != nil {
		t.Fatalf("Resolver.Close failed: %v", err)
	}
	if got := rawMain.closed.Load(); got != 1 {
		t.Fatalf("expected wrapped main client closed once (deduped), got %d", got)
	}
	if got := rawPolicy.closed.Load(); got != 1 {
		t.Fatalf("expected wrapped policy client closed once, got %d", got)
	}
}

func TestDoHDoQDoTRejectQueriesAfterClose(t *testing.T) {
	u, _ := url.Parse("https://dns.google/dns-query")
	doh := &dnsOverHTTPS{url: u}
	if err := doh.Close(); err != nil {
		t.Fatalf("doh.Close: %v", err)
	}
	if _, _, err := doh.getClient(context.Background()); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("expected net.ErrClosed from closed DoH getClient, got %v", err)
	}

	doq := &dnsOverQUIC{addr: "quic://dns.adguard-dns.com:853"}
	if err := doq.Close(); err != nil {
		t.Fatalf("doq.Close: %v", err)
	}
	if _, err := doq.getOrReplaceConnection(context.Background(), true, nil); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("expected net.ErrClosed from closed DoQ getOrReplaceConnection, got %v", err)
	}

	dot := &dnsOverTLS{host: "1.1.1.1", port: "853"}
	if err := dot.Close(); err != nil {
		t.Fatalf("dot.Close: %v", err)
	}
	msg := new(D.Msg)
	msg.SetQuestion("example.com.", D.TypeA)
	if _, err := dot.ExchangeContext(context.Background(), msg); !errors.Is(err, net.ErrClosed) {
		t.Fatalf("expected net.ErrClosed from closed DoT ExchangeContext, got %v", err)
	}
}

func TestResolversCloseClosesSubResolversAndDeduplicates(t *testing.T) {
	shared := &trackingClosableClient{}
	proxyOnly := &trackingClosableClient{}
	directOnly := &trackingClosableClient{}

	rs := Resolvers{
		Resolver:       &Resolver{main: []dnsClient{shared}},
		ProxyResolver:  &Resolver{main: []dnsClient{shared, proxyOnly}},
		DirectResolver: &Resolver{main: []dnsClient{shared, directOnly}},
	}
	if err := rs.Close(); err != nil {
		t.Fatalf("Resolvers.Close failed: %v", err)
	}
	if got := shared.closed.Load(); got != 1 {
		t.Fatalf("expected shared client closed once across Resolvers, got %d", got)
	}
	if got := proxyOnly.closed.Load(); got != 1 {
		t.Fatalf("expected proxyOnly client closed once, got %d", got)
	}
	if got := directOnly.closed.Load(); got != 1 {
		t.Fatalf("expected directOnly client closed once, got %d", got)
	}
}

