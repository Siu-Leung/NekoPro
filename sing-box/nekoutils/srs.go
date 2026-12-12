package nekoutils

import (
	"errors"

	"github.com/sagernet/sing-box/option"
)

// ErrGeoCodeNotFound indicates that the geoip/geosite database was opened
// successfully, but the requested category/country code does not exist in it.
var ErrGeoCodeNotFound = errors.New("geo category code not found")

var GetGeoIPHeadlessRules func(name string) ([]option.HeadlessRule, error)

var GetGeoSiteHeadlessRules func(name string) ([]option.HeadlessRule, error)
