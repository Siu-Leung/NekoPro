package dns

import (
	"context"
	"net/netip"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	mDNS "github.com/miekg/dns"
)

func TestRC3FallbackShortBudgetDoesNotStarveBackup(t *testing.T) {
	// 300ms caller budget: primary fails slowly at 260ms (> old 250ms floor, old would give backup only 40ms),
	// backup needs 100ms. With fair share (150ms cap on primary), backup gets enough budget to answer in time.
	primary := &fakeDNSTransport{tag: "slow", delay: 260 * time.Millisecond, exchangeErr: context.DeadlineExceeded}
	backup := &fakeDNSTransport{tag: "healthy", delay: 100 * time.Millisecond, address: netip.MustParseAddr("192.0.2.99")}
	aggregate := testFallbackTransport(t, []string{"slow", "healthy"}, primary, backup, &fakeDNSTransport{tag: "default", address: netip.MustParseAddr("192.0.2.1")}, &fakeDNSTransport{tag: "group-aggregate-1", address: netip.MustParseAddr("192.0.2.2")})
	ctx, cancel := context.WithTimeout(t.Context(), 300*time.Millisecond)
	defer cancel()
	resp, err := aggregate.Exchange(ctx, new(mDNS.Msg).SetQuestion("budget-rc3.example.", mDNS.TypeA))
	require.NoError(t, err)
	require.Len(t, MessageToAddresses(resp), 1)
}
