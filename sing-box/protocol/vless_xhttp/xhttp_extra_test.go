package vless_xhttp

import (
	"testing"

	"github.com/metacubex/mihomo/adapter/outbound"
)

func TestApplyXHTTPExtraMapsFullMihomoAndXrayOptions(t *testing.T) {
	raw := `{
		"x-padding-bytes": "100-500",
		"x-padding-obfs-mode": true,
		"x-padding-key": "padkey",
		"x-padding-header": "X-Pad",
		"x-padding-placement": "header",
		"x-padding-method": "repeat-x",
		"uplink-http-method": "PUT",
		"session-placement": "cookie",
		"session-key": "sid",
		"seq-placement": "query",
		"seq-key": "seq",
		"uplink-data-placement": "body",
		"uplink-data-key": "data",
		"uplink-chunk-size": "4096",
		"no-grpc-header": true,
		"sc-max-each-post-bytes": "1000000",
		"sc-min-posts-interval-ms": "30",
		"max-receive-buffer-per-stream": 2097152,
		"reuse-settings": {
			"max-concurrency": "16-32",
			"max-connections": "0",
			"c-max-reuse-times": "64",
			"h-max-request-times": "600-900",
			"h-max-reusable-secs": "1800-3000",
			"h-keep-alive-period": 15
		},
		"download-settings": {
			"path": "/dl",
			"host": "dl.origin.example",
			"server": "dl-edge.cdn.example",
			"port": 8443,
			"tls": true,
			"servername": "dl.origin.example",
			"client-fingerprint": "chrome",
			"alpn": ["h2"],
			"headers": {"X-DL": "1"}
		}
	}`
	var opts outbound.XHTTPOptions
	if err := applyXHTTPExtraWithResolver(&opts, raw, nil); err != nil {
		t.Fatalf("applyXHTTPExtra failed: %v", err)
	}
	if opts.XPaddingBytes != "100-500" || !opts.XPaddingObfsMode || opts.XPaddingKey != "padkey" ||
		opts.XPaddingHeader != "X-Pad" || opts.XPaddingPlacement != "header" || opts.XPaddingMethod != "repeat-x" {
		t.Fatalf("unexpected padding settings: %+v", opts)
	}
	if opts.UplinkHTTPMethod != "PUT" || opts.SessionPlacement != "cookie" || opts.SessionKey != "sid" ||
		opts.SeqPlacement != "query" || opts.SeqKey != "seq" || opts.UplinkChunkSize != "4096" {
		t.Fatalf("unexpected session/seq/uplink settings: %+v", opts)
	}
	if !opts.NoGRPCHeader || opts.MaxReceiveBufferPerStream != 2097152 {
		t.Fatalf("unexpected grpc/buffer settings: %+v", opts)
	}
	if opts.ReuseSettings == nil || opts.ReuseSettings.MaxConcurrency != "16-32" || opts.ReuseSettings.HKeepAlivePeriod != 15 {
		t.Fatalf("unexpected ReuseSettings: %+v", opts.ReuseSettings)
	}
	if opts.DownloadSettings == nil || opts.DownloadSettings.Server == nil || *opts.DownloadSettings.Server != "dl-edge.cdn.example" ||
		opts.DownloadSettings.Port == nil || *opts.DownloadSettings.Port != 8443 ||
		opts.DownloadSettings.ServerName == nil || *opts.DownloadSettings.ServerName != "dl.origin.example" ||
		opts.DownloadSettings.ClientFingerprint == nil || *opts.DownloadSettings.ClientFingerprint != "chrome" {
		t.Fatalf("unexpected DownloadSettings: %+v", opts.DownloadSettings)
	}
}
