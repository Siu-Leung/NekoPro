package outbound

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/pem"
	"errors"
	"fmt"
	"strings"

	"github.com/metacubex/mihomo/component/ech"
	"github.com/metacubex/mihomo/component/resolver"
)

type ECHOptions struct {
	Enable bool   `proxy:"enable,omitempty" obfs:"enable,omitempty"`
	Config string `proxy:"config,omitempty" obfs:"config,omitempty"`

	QueryServerName string            `proxy:"query-server-name,omitempty" obfs:"query-server-name,omitempty"`
	Resolver        resolver.Resolver `proxy:"-" obfs:"-"`
}

func decodeECHConfigList(raw string) ([]byte, error) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return nil, nil
	}
	if strings.Contains(trimmed, "-----BEGIN") {
		if block, rest := pem.Decode([]byte(trimmed)); block != nil {
			if len(bytes.TrimSpace(rest)) > 0 {
				return nil, errors.New("unexpected trailing data in ech config PEM")
			}
			if block.Type != "ECH CONFIGS" && block.Type != "ECH CONFIG" {
				return nil, fmt.Errorf("unexpected PEM block type %q for ech config", block.Type)
			}
			if len(block.Bytes) == 0 {
				return nil, errors.New("empty ech config PEM payload")
			}
			return block.Bytes, nil
		}
		// Handle single-line or non-canonical PEM wrappers (e.g. "-----BEGIN ECH CONFIGS----- <b64> -----END ECH CONFIGS-----").
		matchedHeader := false
		for _, pair := range [][2]string{
			{"-----BEGIN ECH CONFIGS-----", "-----END ECH CONFIGS-----"},
			{"-----BEGIN ECH CONFIG-----", "-----END ECH CONFIG-----"},
		} {
			if strings.HasPrefix(trimmed, pair[0]) && strings.HasSuffix(trimmed, pair[1]) {
				trimmed = strings.TrimSuffix(strings.TrimPrefix(trimmed, pair[0]), pair[1])
				matchedHeader = true
				break
			}
		}
		if !matchedHeader {
			return nil, errors.New("invalid ech config PEM block")
		}
	}
	compact := strings.Map(func(r rune) rune {
		switch r {
		case ' ', '\t', '\r', '\n':
			return -1
		default:
			return r
		}
	}, trimmed)
	if compact == "" {
		return nil, errors.New("empty ech config string")
	}
	list, err := base64.StdEncoding.DecodeString(compact)
	if err != nil {
		return nil, fmt.Errorf("base64 decode ech config string failed: %v", err)
	}
	if len(list) == 0 {
		return nil, errors.New("empty decoded ech config")
	}
	return list, nil
}

func (o ECHOptions) Parse() (*ech.Config, error) {
	if !o.Enable {
		return nil, nil
	}
	echConfig := &ech.Config{}
	if strings.TrimSpace(o.Config) != "" {
		list, err := decodeECHConfigList(o.Config)
		if err != nil {
			return nil, err
		}
		echConfig.GetEncryptedClientHelloConfigList = func(ctx context.Context, serverName string) ([]byte, error) {
			return list, nil
		}
	} else {
		echResolver := o.Resolver
		echConfig.GetEncryptedClientHelloConfigList = func(ctx context.Context, serverName string) ([]byte, error) {
			if o.QueryServerName != "" { // overrides the domain name used for ECH HTTPS record queries
				serverName = o.QueryServerName
			}
			r := echResolver
			if r == nil {
				r = resolver.ProxyServerHostResolver
			}
			return resolver.ResolveECHWithResolver(ctx, serverName, r)
		}
	}
	return echConfig, nil
}
