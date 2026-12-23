package fakeip

import (
	"context"
	"net/netip"
	"sync"
	"sync/atomic"

	"github.com/sagernet/sing-box/adapter"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	"github.com/sagernet/sing/service"
)

const reservedAddressCount = 1024

var _ adapter.FakeIPStore = (*Store)(nil)

type Store struct {
	ctx     context.Context
	logger  logger.Logger
	storage adapter.FakeIPStorage

	addressAccess sync.Mutex
	inet4         addressPool
	inet6         addressPool
	closed        atomic.Bool
	closeOnce     sync.Once
	closeErr      error
}

type addressPool struct {
	addressRange  netip.Prefix
	last          netip.Addr
	reservedStep  int
	current       netip.Addr
	reservedEnd   netip.Addr
	reservedCount int
}

func NewStore(ctx context.Context, logger logger.Logger, inet4Range netip.Prefix, inet6Range netip.Prefix) (*Store, error) {
	if inet4Range.IsValid() && inet4Range.Addr().BitLen()-inet4Range.Bits() < 2 {
		return nil, E.New("inet4_range must have at least 2 host bits")
	}
	if inet6Range.IsValid() && inet6Range.Addr().BitLen()-inet6Range.Bits() < 2 {
		return nil, E.New("inet6_range must have at least 2 host bits")
	}
	return &Store{
		ctx:    ctx,
		logger: logger,
		inet4:  newAddressPool(inet4Range),
		inet6:  newAddressPool(inet6Range),
	}, nil
}

func newAddressPool(addressRange netip.Prefix) addressPool {
	pool := addressPool{
		addressRange: addressRange,
	}
	if addressRange.IsValid() {
		pool.last = broadcastAddress(addressRange)
		hostBits := addressRange.Addr().BitLen() - addressRange.Bits()
		if hostBits > 11 {
			pool.reservedStep = reservedAddressCount
		} else {
			addressCount := 1 << hostBits
			pool.reservedStep = max((addressCount-3)/2, 1)
		}
	}
	return pool
}

func broadcastAddress(prefix netip.Prefix) netip.Addr {
	addr := prefix.Addr()
	raw := addr.As16()
	bits := prefix.Bits()
	if addr.Is4() {
		bits += 96
	}
	for i := bits; i < 128; i++ {
		raw[i/8] |= 1 << (7 - i%8)
	}
	if addr.Is4() {
		return netip.AddrFrom4([4]byte(raw[12:]))
	}
	return netip.AddrFrom16(raw)
}

func (p *addressPool) next(current netip.Addr) netip.Addr {
	address := current.Next()
	if address == p.last || !p.addressRange.Contains(address) {
		address = p.addressRange.Addr().Next().Next()
	}
	return address
}

func (p *addressPool) resetCurrent() {
	if p.addressRange.IsValid() {
		p.current = p.addressRange.Addr().Next()
	} else {
		p.current = netip.Addr{}
	}
	p.resetReservation()
}

func (p *addressPool) resetReservation() {
	p.reservedCount = 0
	p.reservedEnd = p.current
}

func (s *Store) Start() error {
	var storage adapter.FakeIPStorage
	cacheFile := service.FromContext[adapter.CacheFile](s.ctx)
	if cacheFile != nil && cacheFile.StoreFakeIP() {
		storage = cacheFile
	}
	if storage == nil {
		storage = NewMemoryStorage()
	}
	metadata := storage.FakeIPMetadata()
	if metadata != nil {
		v4Match := metadata.Inet4Range == s.inet4.addressRange
		v6Match := metadata.Inet6Range == s.inet6.addressRange
		v4RangeChanged := metadata.Inet4Range.IsValid() && s.inet4.addressRange.IsValid() && !v4Match
		v6RangeChanged := metadata.Inet6Range.IsValid() && s.inet6.addressRange.IsValid() && !v6Match
		switch {
		case v4Match && v6Match:
			s.inet4.current = metadata.Inet4Current
			s.inet6.current = metadata.Inet6Current
			s.inet4.reservedEnd = s.inet4.current
			s.inet6.reservedEnd = s.inet6.current
		case v4RangeChanged || v6RangeChanged:
			// The prefix itself changed; stale entries in the old range cannot be
			// addressed by the new range, so reset both cursors and stored records.
			s.inet4.resetCurrent()
			s.inet6.resetCurrent()
			_ = storage.FakeIPReset()
		default:
			// Preserve whichever family was not changed (including its cursor and
			// domain mappings) when only the other family was disabled and re-enabled.
			if v4Match {
				s.inet4.current = metadata.Inet4Current
				s.inet4.reservedEnd = s.inet4.current
			} else {
				s.inet4.resetCurrent()
			}
			if v6Match {
				s.inet6.current = metadata.Inet6Current
				s.inet6.reservedEnd = s.inet6.current
			} else {
				s.inet6.resetCurrent()
			}
			_ = storage.FakeIPSaveMetadata(&adapter.FakeIPMetadata{
				Inet4Range:   s.inet4.addressRange,
				Inet6Range:   s.inet6.addressRange,
				Inet4Current: s.inet4.current,
				Inet6Current: s.inet6.current,
			})
		}
	} else {
		s.inet4.resetCurrent()
		s.inet6.resetCurrent()
		_ = storage.FakeIPReset()
	}
	s.storage = storage
	s.closeOnce = sync.Once{}
	s.closeErr = nil
	s.closed.Store(false)
	return nil
}

func (s *Store) Contains(address netip.Addr) bool {
	return s.inet4.addressRange.Contains(address) || s.inet6.addressRange.Contains(address)
}

func (s *Store) Close() error {
	s.closeOnce.Do(func() {
		s.closed.Store(true)
		if s.storage == nil {
			return
		}
		s.addressAccess.Lock()
		defer s.addressAccess.Unlock()
		s.inet4.resetReservation()
		s.inet6.resetReservation()
		s.closeErr = s.storage.FakeIPSaveMetadata(&adapter.FakeIPMetadata{
			Inet4Range:   s.inet4.addressRange,
			Inet6Range:   s.inet6.addressRange,
			Inet4Current: s.inet4.current,
			Inet6Current: s.inet6.current,
		})
	})
	return s.closeErr
}

func (s *Store) Create(domain string, isIPv6 bool) (netip.Addr, error) {
	if s.closed.Load() || s.storage == nil {
		return netip.Addr{}, E.New("fakeip store is not started")
	}
	pool := &s.inet4
	if isIPv6 {
		pool = &s.inet6
	}
	if !pool.addressRange.IsValid() {
		if isIPv6 {
			return netip.Addr{}, E.New("missing IPv6 fakeip address range")
		}
		return netip.Addr{}, E.New("missing IPv4 fakeip address range")
	}
	if address, loaded := s.storage.FakeIPLoadDomain(domain, isIPv6); loaded && pool.addressRange.Contains(address) {
		return address, nil
	}

	s.addressAccess.Lock()
	defer s.addressAccess.Unlock()

	if s.closed.Load() || s.storage == nil {
		return netip.Addr{}, E.New("fakeip store is not started")
	}

	// Double-check after acquiring lock
	if address, loaded := s.storage.FakeIPLoadDomain(domain, isIPv6); loaded && pool.addressRange.Contains(address) {
		return address, nil
	}

	if !pool.current.IsValid() {
		if isIPv6 {
			return netip.Addr{}, E.New("missing IPv6 fakeip address range")
		}
		return netip.Addr{}, E.New("missing IPv4 fakeip address range")
	}
	if pool.reservedCount == 0 {
		reservedEnd := pool.current
		for range pool.reservedStep {
			reservedEnd = pool.next(reservedEnd)
		}
		metadata := &adapter.FakeIPMetadata{
			Inet4Range:   s.inet4.addressRange,
			Inet6Range:   s.inet6.addressRange,
			Inet4Current: s.inet4.reservedEnd,
			Inet6Current: s.inet6.reservedEnd,
		}
		if isIPv6 {
			metadata.Inet6Current = reservedEnd
		} else {
			metadata.Inet4Current = reservedEnd
		}
		err := s.storage.FakeIPReserve(metadata, pool.current, reservedEnd)
		if err != nil {
			return netip.Addr{}, E.Cause(err, "save fakeip metadata")
		}
		pool.reservedEnd = reservedEnd
		pool.reservedCount = pool.reservedStep
	}
	nextAddr := pool.next(pool.current)
	err := s.storage.FakeIPStore(nextAddr, domain)
	if err != nil {
		s.logger.Warn("save FakeIP cache: ", err)
		return netip.Addr{}, E.Cause(err, "save FakeIP cache")
	}
	pool.reservedCount--
	pool.current = nextAddr
	return nextAddr, nil
}

func (s *Store) Lookup(address netip.Addr) (string, bool) {
	if s.closed.Load() || s.storage == nil || !s.Contains(address) {
		return "", false
	}
	return s.storage.FakeIPLoad(address)
}

func (s *Store) Reset() error {
	s.addressAccess.Lock()
	defer s.addressAccess.Unlock()
	if s.closed.Load() || s.storage == nil {
		return nil
	}
	if err := s.storage.FakeIPReset(); err != nil {
		return err
	}
	s.inet4.resetCurrent()
	s.inet6.resetCurrent()
	return nil
}
