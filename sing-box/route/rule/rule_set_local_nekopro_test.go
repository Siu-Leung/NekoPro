package rule

import (
	"context"
	"errors"
	"fmt"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/nekoutils"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/logger"
)

func TestLocalRuleSetGracefullyIgnoresMissingGeoCodesAndFailsOnIOError(t *testing.T) {
	savedGeoSite := nekoutils.GetGeoSiteHeadlessRules
	savedGeoIP := nekoutils.GetGeoIPHeadlessRules
	t.Cleanup(func() {
		nekoutils.GetGeoSiteHeadlessRules = savedGeoSite
		nekoutils.GetGeoIPHeadlessRules = savedGeoIP
	})

	ioFailure := errors.New("corrupt geosite database header")
	nekoutils.GetGeoSiteHeadlessRules = func(name string) ([]option.HeadlessRule, error) {
		switch name {
		case "win-spy":
			return nil, fmt.Errorf("%w: geosite code %q not found", nekoutils.ErrGeoCodeNotFound, name)
		case "corrupt":
			return nil, ioFailure
		default:
			return []option.HeadlessRule{
				{
					Type: C.RuleTypeDefault,
					DefaultOptions: option.DefaultHeadlessRule{
						DomainSuffix: []string{"example.cn"},
					},
				},
			}, nil
		}
	}
	nekoutils.GetGeoIPHeadlessRules = func(name string) ([]option.HeadlessRule, error) {
		return nil, fmt.Errorf("%w: no networks found for country code: %s", nekoutils.ErrGeoCodeNotFound, name)
	}

	// 1. Missing geosite category (e.g. win-spy) must NOT abort router initialization; it returns an empty non-matching rule-set.
	missingGeoSiteRS, err := NewLocalRuleSet(context.Background(), logger.NOP(), "geosite-win-spy", option.RuleSet{
		Type: C.RuleSetTypeLocal,
		LocalOptions: option.LocalRuleSet{
			Path: "geosite:win-spy",
		},
	})
	if err != nil {
		t.Fatalf("expected missing geosite:win-spy to degrade gracefully, got error: %v", err)
	}
	if missingGeoSiteRS.Match(&adapter.InboundContext{Domain: "telemetry.microsoft.com"}) {
		t.Fatalf("empty fallback rule-set must never match traffic")
	}
	_ = missingGeoSiteRS.Metadata()
	_ = missingGeoSiteRS.ExtractIPSet()
	_ = missingGeoSiteRS.String()

	// 2. Missing geoip category must also degrade gracefully.
	missingGeoIPRS, err := NewLocalRuleSet(context.Background(), logger.NOP(), "geoip-zz", option.RuleSet{
		Type: C.RuleSetTypeLocal,
		LocalOptions: option.LocalRuleSet{
			Path: "geoip:zz",
		},
	})
	if err != nil {
		t.Fatalf("expected missing geoip:zz to degrade gracefully, got error: %v", err)
	}
	if missingGeoIPRS.Match(&adapter.InboundContext{Domain: "example.com"}) {
		t.Fatalf("empty fallback geoip rule-set must never match traffic")
	}

	// 3. Real database I/O or corruption errors MUST still fail closed!
	if _, err := NewLocalRuleSet(context.Background(), logger.NOP(), "geosite-corrupt", option.RuleSet{
		Type: C.RuleSetTypeLocal,
		LocalOptions: option.LocalRuleSet{
			Path: "geosite:corrupt",
		},
	}); !errors.Is(err, ioFailure) {
		t.Fatalf("expected database corruption error to propagate, got: %v", err)
	}

	// 4. Valid category continues matching normally.
	validRS, err := NewLocalRuleSet(context.Background(), logger.NOP(), "geosite-cn", option.RuleSet{
		Type: C.RuleSetTypeLocal,
		LocalOptions: option.LocalRuleSet{
			Path: "geosite:cn",
		},
	})
	if err != nil {
		t.Fatalf("valid geosite:cn failed: %v", err)
	}
	if !validRS.Match(&adapter.InboundContext{Domain: "www.example.cn"}) {
		t.Fatalf("expected www.example.cn to match geosite:cn")
	}
}
