package libcore

import (
	"bytes"
	"net/netip"
	"os"
	"path/filepath"
	"testing"

	"github.com/sagernet/sing-box/common/geosite"
	"github.com/sagernet/sing-box/common/srs"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/json/badoption"
	"github.com/ulikunitz/xz"
)

func TestValidateRuleAssetDecodesStagedGeoDatabases(t *testing.T) {
	dir := t.TempDir()
	ip := writeTestGeoipDB(t, dir, "cn")
	mirror := writeTypedTestGeoipDB(t, t.TempDir(), "jp", "regional-geoip")
	site := writeTestGeositeDB(t, dir, map[string][]geosite.Item{
		"cn": {{Type: geosite.RuleTypeDomainSuffix, Value: "example.cn"}},
		"other": {
			{Type: geosite.RuleTypeDomain, Value: "example.org"},
			{Type: geosite.RuleTypeDomainRegex, Value: "^service[0-9]+[.]example$"},
		},
	})
	for _, tc := range []struct {
		file, name string
		want       bool
	}{
		{ip, geoipDat, true}, {mirror, geoipDat, true}, {site, geositeDat, true},
		{site, geoipDat, false}, {ip, geositeDat, false},
		{ip, "custom.db", true}, {site, "custom.db", true},
	} {
		err := ValidateRuleAsset(tc.file, tc.name)
		if (err == nil) != tc.want {
			t.Fatalf("validate %s as %s: %v", filepath.Base(tc.file), tc.name, err)
		}
	}
}

func TestValidateRuleAssetSRSVersions(t *testing.T) {
	path := filepath.Join(t.TempDir(), "staged.tmp")
	for version := uint8(C.RuleSetVersion1); version <= C.RuleSetVersionCurrent; version++ {
		options := option.DefaultHeadlessRule{
			DomainSuffix: []string{"example.org"},
			IPCIDR:       []string{"192.0.2.0/24"},
		}
		if version >= C.RuleSetVersion4 {
			prefix := badoption.Prefixable(netip.MustParsePrefix("192.0.2.1/32"))
			options.DefaultInterfaceAddress = []*badoption.Prefixable{&prefix}
		}
		if version >= C.RuleSetVersion5 {
			options.PackageNameRegex = []string{"^org[.]example$"}
		}
		var buf bytes.Buffer
		data := option.PlainRuleSet{Rules: []option.HeadlessRule{
			{Type: C.RuleTypeDefault, DefaultOptions: options},
		}}
		if err := srs.Write(&buf, data, version); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, buf.Bytes(), 0o600); err != nil {
			t.Fatal(err)
		}
		if err := ValidateRuleAsset(path, "regional.db"); err != nil {
			t.Fatalf("SRS v%d: %v", version, err)
		}
		if err := ValidateRuleAsset(path, geositeDat); err == nil {
			t.Fatalf("SRS v%d cannot replace geosite.db", version)
		}
		if err := srs.Verify(&buf, 1, func(option.HeadlessRule) error { return nil }); err == nil {
			t.Fatalf("SRS v%d exceeded the test's one-byte decoded budget", version)
		}
	}
}

func TestUnxzProtectsBundledRuleDestination(t *testing.T) {
	dir := t.TempDir()
	ip := writeTestGeoipDB(t, dir, "cn")
	original, err := os.ReadFile(ip)
	if err != nil {
		t.Fatal(err)
	}
	var compressed bytes.Buffer
	writer, err := xz.NewWriter(&compressed)
	if err != nil {
		t.Fatal(err)
	}
	var payload bytes.Buffer
	if err := geosite.Write(&payload, map[string][]geosite.Item{
		"example": {{Type: geosite.RuleTypeDomain, Value: "example.org"}},
	}); err != nil {
		t.Fatal(err)
	}
	if _, err := writer.Write(payload.Bytes()); err != nil {
		t.Fatal(err)
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	archive := filepath.Join(dir, "bundled.xz")
	if err := os.WriteFile(archive, compressed.Bytes(), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := Unxz(archive, ip); err == nil {
		t.Fatal("a GeoSite archive must not replace GeoIP")
	}
	if after, err := os.ReadFile(ip); err != nil || !bytes.Equal(original, after) {
		t.Fatalf("the previous GeoIP file changed: %v", err)
	}
	if err := Unxz(archive, filepath.Join(dir, geositeDat)); err != nil {
		t.Fatal(err)
	}
}
