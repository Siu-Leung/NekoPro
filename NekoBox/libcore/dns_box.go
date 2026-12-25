// libbox/dns.go

package libcore

import (
	"context"
	"net/netip"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/option"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/task"

	mDNS "github.com/miekg/dns"
)

var rawQueryFunc func(ctx context.Context, networkHandle int64, request []byte) ([]byte, error)

type LocalDNSTransport interface {
	Raw() bool
	NetworkHandle() int64
	Lookup(ctx *ExchangeContext, network string, domain string) error
	Exchange(ctx *ExchangeContext, message []byte) error
}

var gLocalDNSTransport atomic.Pointer[platformLocalDNSTransport]

func currentLocalDNSTransport() adapter.DNSTransport {
	tr := gLocalDNSTransport.Load()
	if tr == nil {
		return nil
	}
	return tr
}

type platformLocalDNSTransport struct {
	dns.TransportAdapter
	iif LocalDNSTransport
	raw bool
}

func newPlatformTransport(iif LocalDNSTransport, tag string, options option.LocalDNSServerOptions) *platformLocalDNSTransport {
	if iif == nil {
		return nil
	}
	return &platformLocalDNSTransport{
		TransportAdapter: dns.NewTransportAdapterWithLocalOptions(constant.DNSTypeLocal, tag, options),
		iif:              iif,
		raw:              iif.Raw(),
	}
}

var _ adapter.DNSTransport = (*platformLocalDNSTransport)(nil)

func (p *platformLocalDNSTransport) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	return nil
}

func (p *platformLocalDNSTransport) Close() error {
	return nil
}

// Reset implements adapter.DNSTransport. The platform DNS transport has no
// persistent connections to close, so reset is a no-op.
func (p *platformLocalDNSTransport) Reset() {
}

func (p *platformLocalDNSTransport) ExchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(response *mDNS.Msg, err error)) {
	go func() {
		response, err := p.Exchange(ctx, message)
		callback(response, err)
	}()
}

// missingPhysicalNetworkHandle is returned by LocalResolverImpl.networkHandle()
// when NekoPro's VPN TUN is active (in :bg or UI) and no physical network is
// available. Exact -1 (0xffffffff_ffffffff) never collides with any valid
// Android net_handle_t (whose low 32 bits carry magic 0xcafed00d, or 0).
const missingPhysicalNetworkHandle int64 = -1

func (p *platformLocalDNSTransport) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	if p.raw && rawQueryFunc != nil {
		// Raw - Android 10 及以上才有
		networkHandle := p.iif.NetworkHandle()
		if networkHandle == missingPhysicalNetworkHandle ||
			(isBgProcess && networkHandle == 0 && hasActiveVpnMainInstance()) {
			// WHY: Passing 0 (NETWORK_UNSPECIFIED) to android_res_nsend while NekoPro's
			// VPN TUN is active binds the query to Android's default network (tun0),
			// causing recursive DNS loops or FakeIP leaks in both :bg and UI test boxes.
			// Proxy-only mode (hasTunInbound == false) legitimately uses 0 when chained
			// over a third-party VPN or unvalidated LAN.
			return nil, syscall.ENETUNREACH
		}
		messageBytes, err := message.Pack()
		if err != nil {
			return nil, err
		}
		msg, err := rawQueryFunc(ctx, networkHandle, messageBytes)
		if err != nil {
			return nil, err
		}
		responseMessage := new(mDNS.Msg)
		err = responseMessage.Unpack(msg)
		if err != nil {
			return nil, err
		}
		return responseMessage, nil
	} else if p.raw {
		messageBytes, err := message.Pack()
		if err != nil {
			return nil, err
		}
		done := make(chan struct{})
		response := &ExchangeContext{
			context: ctx,
			doneCh:  done,
			done: func() {
				close(done)
			},
		}
		defer response.finish(nil)

		var group task.Group
		group.Append0(func(ctx context.Context) error {
			if err := p.iif.Exchange(response, messageBytes); err != nil {
				return err
			}
			select {
			case <-done:
			case <-ctx.Done():
				return context.Canceled
			}
			return response.error
		})
		if err := group.Run(ctx); err != nil {
			return nil, err
		}
		responseCopy := response.message
		return &responseCopy, nil
	} else {
		// Lookup - Android 10 以下
		if len(message.Question) == 0 {
			return nil, E.New("empty DNS question")
		}
		question := message.Question[0]
		var network string
		switch question.Qtype {
		case mDNS.TypeA:
			network = "ip4"
		case mDNS.TypeAAAA:
			network = "ip6"
		default:
			return nil, E.New("only IP queries are supported by current version of Android")
		}

		done := make(chan struct{})
		response := &ExchangeContext{
			context: ctx,
			doneCh:  done,
			done: func() {
				close(done)
			},
		}
		defer response.finish(nil)

		var responseAddrs []netip.Addr
		var group task.Group
		group.Append0(func(ctx context.Context) error {
			err := p.iif.Lookup(response, network, question.Name)
			if err != nil {
				return err
			}
			select {
			case <-done:
			case <-ctx.Done():
				return context.Canceled
			}
			if response.error != nil {
				return response.error
			}
			responseAddrs = response.addresses
			return nil
		})
		err := group.Run(ctx)
		if err != nil {
			return nil, err
		}
		return dns.FixedResponse(message.Id, question, responseAddrs, constant.DefaultDNSTTL), nil
	}
}

type Func interface {
	Invoke() error
}

type ExchangeContext struct {
	context   context.Context
	doneCh    <-chan struct{}
	once      sync.Once
	message   mDNS.Msg
	addresses []netip.Addr
	error     error
	done      func()
}

func (c *ExchangeContext) finish(fn func()) {
	if c == nil {
		return
	}
	c.once.Do(func() {
		if fn != nil {
			fn()
		}
		if c.done != nil {
			c.done()
		}
	})
}

func (c *ExchangeContext) OnCancel(callback Func) {
	if c == nil || callback == nil || c.context == nil {
		return
	}
	go func() {
		select {
		case <-c.context.Done():
			_ = callback.Invoke()
		case <-c.doneCh:
		}
	}()
}

func (c *ExchangeContext) Success(result string) {
	c.finish(func() {
		lines := strings.Split(result, "\n")
		addrs := make([]netip.Addr, 0, len(lines))
		for _, line := range lines {
			trimmed := strings.Trim(strings.TrimSpace(line), "[]")
			if trimmed == "" {
				continue
			}
			addr, err := netip.ParseAddr(trimmed)
			if err != nil {
				continue
			}
			if addr.Zone() != "" {
				addr = addr.WithZone("")
			}
			addrs = append(addrs, addr)
		}
		c.addresses = addrs
	})
}

func (c *ExchangeContext) RawSuccess(result []byte) {
	c.finish(func() {
		err := c.message.Unpack(result)
		if err != nil {
			c.error = E.Cause(err, "parse response")
		}
	})
}

func (c *ExchangeContext) ErrorCode(code int32) {
	c.finish(func() {
		c.error = dns.RcodeError(code)
	})
}

func (c *ExchangeContext) ErrnoCode(code int32) {
	c.finish(func() {
		c.error = syscall.Errno(code)
	})
}
