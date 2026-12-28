package dns

import (
	"github.com/metacubex/mihomo/component/trie"
	C "github.com/metacubex/mihomo/constant"
)

type dnsPolicy interface {
	Match(domain string) []dnsClient
}

type domainTriePolicy struct {
	*trie.DomainTrie[[]dnsClient]
}

func (p domainTriePolicy) Match(domain string) []dnsClient {
	record := p.DomainTrie.Search(domain)
	if record != nil {
		return record.Data()
	}
	return nil
}

func (p domainTriePolicy) CloseWithVisited(visited map[any]struct{}) error {
	if p.DomainTrie != nil {
		p.DomainTrie.Foreach(func(_ string, clients []dnsClient) bool {
			closeDNSClientSet(clients, visited)
			return true
		})
	}
	return nil
}

func (p domainTriePolicy) Close() error {
	return p.CloseWithVisited(make(map[any]struct{}))
}

type domainMatcherPolicy struct {
	matcher    C.DomainMatcher
	dnsClients []dnsClient
}

func (p domainMatcherPolicy) Match(domain string) []dnsClient {
	if p.matcher.MatchDomain(domain) {
		return p.dnsClients
	}
	return nil
}

func (p domainMatcherPolicy) CloseWithVisited(visited map[any]struct{}) error {
	closeDNSClientSet(p.dnsClients, visited)
	return nil
}

func (p domainMatcherPolicy) Close() error {
	return p.CloseWithVisited(make(map[any]struct{}))
}
