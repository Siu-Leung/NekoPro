# NekoPro Vendored Upstream Patch & Asset Inventory

NekoPro vendors upstream `SagerNet/sing-box` (`v1.14.8`) and `MetaCubeX/mihomo` (`v1.19.34` merged with upstream `Alpha@5807ee08`) source trees directly in the repository (alongside offline web dashboard archives) for reproducible offline Android builds. This document tracks NekoPro-specific additions, patches, and bundled asset checksums so future upstream updates can be audited and merged cleanly.

## `sing-box/` (based on `SagerNet/sing-box v1.14.8`)
- `constant/version.go`:
  - Syncs `constant.Version` to `"1.14.8"` matching the vendored `SagerNet/sing-box v1.14.8` baseline (enforced in CI `go-tests`).
- `dns/`, `option/dns.go`, `dns/transport_fallback.go`, `dns/transport/multiplexer.go`, `dns/transport/https.go`, `dns/transport/quic/http3.go`:
  - Registers NekoPro's `fallback` DNS transport with explicit ordered member tags, shared by native/bridged node dialers and exact TUN DNS rules. Transport errors and transient DNS responses try the next configured member; successful replies and `NXDOMAIN` are terminal. Final-member timeout honors the caller's remaining deadline without artificial 1.2s truncation, and never adds a global/system fallback.
  - Implements `Upstream()` on `multiplexConn` so UoT UDP DNS stream desync errors are unwrapped and fall back cleanly to DNS-over-TCP.
  - Parses `?query` parameters in DoH/DoH3 `options.Path` via `ApplyDNSQueryPath` (`destinationURL.RawQuery`) without percent-encoding `?` as `%3F`, while preserving explicit `"/"` root paths.
- `common/geosite/reader.go`:
  - Exports sentinel `geosite.ErrCodeNotFound` strictly when `!exists` in `r.domainIndex`, leaving payload `Seek`/`Read` EOF or I/O corruption errors unwrapped so `libcore` fails closed on truncated/corrupt `geosite.db` payloads while isolating genuinely absent category codes.
- `common/tls/`:
  - Backports leaf-certificate SHA-256 pinning from `SagerNet/sing-box v1.15.0-alpha.13` (`option.OutboundTLSOptions.certificate_sha256`, padded Base64), distinct from SPKI `certificate_public_key_sha256`; pin verification runs even when `insecure` is set, and conflicts or unsupported TLS engines fail closed.
- `log/observable.go`:
  - Converts `defaultFactory.level` to `atomic.Uint32` for race-free concurrent `SetLevel` / `Log` access alongside `closeOnce` and synchronized `AttachPlatformWriter`.
- `experimental/clashapi/` (`server.go`, `server_fs.go`, `server_resources.go`, `connections.go`, `api_meta.go`):
  - Constant-time `subtle.ConstantTimeCompare` secret verification for `Authorization: Bearer` and WebSocket `?token=`.
  - Loopback same-origin session cookie fallback (`nekopro_clash_auth`) with strict `Sec-Fetch-Site: same-origin` (rejecting `cross-site`/`none` on `GET`/`HEAD` as well as state-changing methods) and dynamic port-matched IPv4/IPv6 (`::1`) `Origin`/`Referer` CSRF validation for the built-in Android WebView dashboard.
  - Simultaneous isolated `/panel/metacubexd/` and `/panel/yacd/` static mounts (escaping legacy `/ui/` ServiceWorker scope and enabling zero-reload panel switching), `200 OK` self-unregistering ServiceWorker/CacheStorage neutralization for `sw.js` / `registerSW.js` / `workbox-*.js`, `Cache-Control: no-store` on HTML/config entrypoints, and removal of hardcoded `Access-Control-Allow-Origin: *` overrides in `fileServerWithDynamicDir` so `chiRouter`'s configured `cors.Handler` governs static panel routes uniformly.
  - Fixes WebSocket goroutine/subscription leaks across `/logs`, `/traffic`, `/connections`, and `/memory` (`log/observable.go` non-blocking/closed subscriber cleanup, `closeOnce`, and synchronized `AttachPlatformWriter`), rejects `POST /upgrade/ui` when `external_ui_download_url` is unset (preserving bundled offline `metacubexd`), enforces `https://` + public-routable IP dial/redirect SSRF guards on `external_ui_download_url`, plus Zip-Slip path traversal hardening, `externalUIMu` concurrency serialization, bounded download timeouts/caps, and `filemanager.BasePath` staging temp-directory extraction + atomic swap in `/upgrade/ui` (`downloadExternalUI`).
- `transport/v2raywebsocket/client.go`, `transport/v2rayhttpupgrade/client.go`, `transport/v2rayhttp/client.go`:
  - Preserves `?query` parameters in WebSocket upgrade paths without percent-encoding `?`, falls back implicit `Host` header to `tlsConfig.ServerName()` (or `serverAddr` omitting default `:443`/`:80` ports) to prevent CDN edge HTTP 403 rejections, and replaces hardcoded `Go-http-client/1.1` fallback `User-Agent` with a standard browser UA.
- `route/network.go`, `route/conn.go`, `route/rule/rule_set_local.go`:
  - Guards nil `interfaceMonitor` in `DefaultNetworkInterface()` and keeps `pauseManager` awake without logging a false `missing default interface` error when the host platform uses a per-fd `AutoDetectInterfaceControl` stub monitor (`interfaceMonitorStub` on Android `VpnService`).
  - Preserves the 2-goroutine `done.Swap(true)` TCP copy barrier via `tcpCopyState` (`closeOnce`, first-panic preservation, and `safeCloseRecover`) so `onClose` runs at most once even across single/dual/close panics.
  - Guards nil GeoIP/GeoSite rule-set hooks in `LocalRuleSet` and gracefully isolates missing `nekoutils.ErrGeoCodeNotFound` categories (such as Loyalsoldier-only `geosite:win-spy`, with built-in aliases including `claude` -> `anthropic` and `chatgpt` -> `openai` in `libcore/geosite.go`) into empty non-matching `ruleSetContent{}` instances with a warning instead of aborting `Router` startup, while propagating corrupted payload errors fail-closed.
- `option/rule_action.go`, `route/rule/rule_action.go`, `route/route.go`:
  - Preserves `sniff_override_destination` (`OverrideDestination`) on `"action": "sniff"` route rules used by `ConfigBuilder.kt`.
- `protocol/mihomo_adapter/`:
  - Process-global Android VPN socket protection (`InstallProtectHook`, bound atomically to `Start(StartStateInitialize)` across `vless_xhttp`, `masque`, and `mieru` outbounds), `installSingBoxResolverOnce()` wiring (installing `failClosedResolver` for `resolver.SystemResolver`), strict DNS router bridge (`activeDNSRouter`, `strict: true` fail-closed lookup/exchange blocking both `SystemResolver` and non-test `dns-direct`/`dns-local` fallback), per-outbound `NewOutboundResolver` bridge for QUIC/ECH server resolution, per-instance `NewTargetResolver` for UDP/MASQUE target resolution (`IPVersion` honored), init-only `resolver.DisableIPv6 = false`, and UDP resolved packet wrapper.
- `protocol/vless_xhttp/`:
  - VLESS-XHTTP (`splithttp`) outbound adapter backed by mihomo XHTTP transport (`DialerForAPI`, `BasicOption.Resolver`, UDP `TargetResolver`, REALITY, XMUX `extra`, PEM/Base64 ECH with per-outbound `Resolver`, uTLS with fail-closed `parseFingerprintStrict`, and `options.Certificate` mapped to isolated `CustomCAOnly` server `CustomCA` with upfront PEM validation rather than client mTLS).
  - Also carries VLESS Encryption (`encryption`) and a `network: tcp` mode so VLESS Encryption nodes on raw TCP use the mihomo VLESS client; other networks are rejected.
- `protocol/masque/`:
  - Cloudflare WARP / MASQUE (CONNECT-IP over HTTP/3) outbound adapter backed by mihomo MASQUE outbound (`DialerForAPI`, `BasicOption.Resolver` for QUIC server domain resolution, `MasqueOption.TargetResolver` for instance-scoped remote/local DNS resolution, and generation-based client replacement on network changes).
- `protocol/mieru/`:
  - Built-in Mieru outbound adapter backed by mihomo Mieru outbound, with per-outbound `options.DomainResolver` / `ResolveDialer` (rejecting FakeIP transports), UDP `TargetResolver`, `"ip4"`/`"ip6"` filtering wired into `MieruBridgeOption.Resolver`, colon-to-hyphen port-range normalization, uppercase enum normalization for `multiplexing`/`handshake_mode`, and deferred protect-hook release inside background `proxy.Close()` teardown.
- `nekoutils/` & `protocol/group/selector.go`:
  - NekoBox selector callback bridge (`Selector_OnProxySelected`, loaded atomically into local before invocation) and GeoIP/GeoSite rule-set integration hooks.

## `mihomo/` (based on `MetaCubeX/mihomo v1.19.34` + `Alpha@5807ee08`)
- `component/ca/config.go`, `component/tls/{utls,reality}.go`, `transport/vmess/tls.go`, `transport/shadowtls/client.go`, `transport/tlsmirror/`:
  - Added copy-on-write `ReplaceCustomCertificates` for race-free global custom CA updates, plus per-outbound `ca.Option.CustomCA` and `CustomCAOnly` (isolated `x509.NewCertPool()` without system roots) distinct from mTLS client `Certificate` + `PrivateKey`.
  - Fixed reversed `EncryptedClientHelloConfigList` assignment in `utls.go` and switched REALITY certificate signature verification to constant-time `hmac.Equal`.
- `dns/resolver.go`:
  - Provided built-in `defaultParseNameServer` fallback for `dns.ParseNameServer` so embedded outbounds (`masque`, `wireguard`) with `remote-dns-resolve: true` work without importing `mihomo/config`.
- `transport/masque/` (`client_h2.go`, `masque.go`, `l4proxy.go`):
  - Caps HTTP/2 Capsule variable-length integer frame allocation to prevent OOM DoS, replaces `MustNew` panic paths with error propagation, restricts leaf-certificate SHA-256 pinning strictly to `PeerCertificates[0]`, preserves `peerPubKey` verification even when `insecure` is set, and binds `L4Client.DialContext` stream cancellation to `ctx`.
- `transport/vless/` (`conn.go`, `vision/{conn,filter}.go`, `encryption/common.go`) & `transport/xhttp/` (`client.go`, `reuse.go`, `config.go`, `xpadding.go`):
  - Propagates `io.CopyN` errors in `vless.Conn.recvResponse`, converts Vision `ReadBuffer` empty-padding handling to an iterative loop capped at 64 frames, synchronizes `FilterTLS` and direct-mode transitions, bounds VLESS Encryption padding gaps, fixes XHTTP HTTP/3 `gotConn` deadlock and `ctx.Done` response-body cleanup, serializes `ReuseManager` entry teardown, and caps `Range.Rand()`, `session-length`, and `x-padding-bytes`.
- `adapter/outbound/base.go`, `masque.go`, `vless.go`, `ech.go`:
  - Added optional `BasicOption.Resolver` / `BaseOption.Resolver` (propagated via `Base.DialOptions()` -> `dialer.WithResolver(...)`), `ECHOptions.Resolver`, PEM/multi-line Base64 normalization in `ECHOptions.Parse()`, `VlessOption.CustomCA` / `CustomCAOnly` / `XHTTPDownloadSettings.CustomCA`, MTU validation, in-tunnel IP-literal DoH/H3 bootstrap collection, `system`/`dhcp` rejection under `remote-dns-resolve`, and full `outbound.Close()` error-path cleanup in `NewMasque`.
  - Added optional `MasqueOption.TargetResolver` / `Masque.targetResolver` so MASQUE target lookups (`remote-dns-resolve == false`) use the owning instance's DNS router instead of global `resolver.DefaultResolver`.
- `adapter/outbound/mieru_bridge.go` and `mieru_session.go` keep Android integration separate from unmodified upstream `adapter/outbound/mieru.go` (Mihomo v1.19.35).
  - The bridge uses the upstream client configuration validator, public NewClientMuxFromProfile and SOCKS request/response codecs. It owns each handshake so cancellation closes the affected session even during a partial response. NO_WAIT reports lazy handshake completion to the originating generation.
  - Applied configured UDP `MTU` to `mieruclient.ClientConfig.Profile.Mtu` (TCP unaffected).
  - Added optional `MieruBridgeOption.Resolver` (`mierucommon.DNSResolver`) for per-outbound server and UDP target domain resolution.

## Bundled Offline Dashboard Assets (`NekoBox/app/src/main/assets/`)

| Asset Path | Upstream Source & Version | Upstream Artifact Digest | Bundled ZIP SHA-256 | License |
| :--- | :--- | :--- | :--- | :--- |
| `NekoBox/app/src/main/assets/metacubexd.zip` (`metacubexd.version.txt` = `127800`) | [`MetaCubeX/metacubexd` `v1.278.0`](https://github.com/MetaCubeX/metacubexd/releases/tag/v1.278.0) (`compressed-dist.tgz`, repackaged under `MetaCubeXD-dist/`) | `c3cf5952c033dc826a50d56697ceef6d149b21ddf920264a766704ee5d1d9ca8` | `50334de6f8b1ebc3251582fceda91b9b29a57567ab43eabe5a5c0f3fcfe4bd97` | MIT |
| `NekoBox/app/src/main/assets/yacd.zip` (`yacd.version.txt` = `800`) | [`MetaCubeX/Yacd-meta` `v0.8.0`](https://github.com/MetaCubeX/Yacd-meta/releases/tag/v0.8.0) (`gh-pages@255466981cc24030151d27abb395b2b8e0ec7cc1`, repackaged under `Yacd-meta-gh-pages/`) | `3e79c2ab392ddf12f83cc6ad5f30c4642085cea8d357962465c9e11f636a2fbf` | `8b0990b472b9d6db9fde6db08485201a7d7e004eacc10399886064f02f69980d` | MIT |
