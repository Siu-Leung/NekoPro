#!/usr/bin/env bash
set -euo pipefail

# Anti-regression structural invariant checks enforcing single choke points
# across Go core forks and the Android app layer.
failed=0

fail() {
    printf 'INVARIANT VIOLATION: %s\n' "$1" >&2
    failed=1
}

# 1. External UI import entry points must route through RawUpdater external sanitization choke points.
for ui_file in \
    NekoBox/app/src/main/java/io/nekohasekai/sagernet/ui/MainActivity.kt \
    NekoBox/app/src/main/java/io/nekohasekai/sagernet/ui/ConfigurationFragment.kt \
    NekoBox/app/src/main/java/io/nekohasekai/sagernet/ui/ScannerActivity.kt; do
    if grep -nE 'RawUpdater\.parseRaw\(|(^|[^A-Za-z0-9_.])parseProxies\(' "$ui_file"; then
        fail "$ui_file calls raw unsanitized parser directly instead of RawUpdater.parseExternalImport / parseExternalProxies"
    fi
done

# 2. SSH outbound builder must enforce host_key unconditionally across all auth modes.
ssh_fmt=NekoBox/app/src/main/java/io/nekohasekai/sagernet/fmt/ssh/SSHFmt.kt
if grep -nE 'if\s*\(\s*!bean\.password\.isNullOrEmpty\(\)\s*&&\s*host_key\.isNullOrEmpty\(\)\s*\)' "$ssh_fmt"; then
    fail "$ssh_fmt restricts MissingSshHostKeyException to password auth only"
fi
if ! grep -q 'if (host_key.isNullOrEmpty())' "$ssh_fmt"; then
    fail "$ssh_fmt is missing unconditional host_key enforcement"
fi

# 3. Multiplexed protocol wrappers in sing-box/protocol must use common/releaseconn instead of hand-rolled trackedConn.
if grep -rnE 'type[[:space:]]+trackedConn[[:space:]]+struct' sing-box/protocol/; then
    fail "sing-box/protocol defines hand-rolled trackedConn bypassing common/releaseconn CloseWrite preservation"
fi

# 4. mihomo certificate fingerprint verification must verify configured ServerName/IP SAN via ExpectedServerName.
if ! grep -q 'func ExpectedServerName(' mihomo/component/ca/fingerprint.go; then
    fail "mihomo/component/ca/fingerprint.go is missing ExpectedServerName helper"
fi
for tls_caller in mihomo/component/ca/config.go mihomo/transport/restls/restls.go; do
    if ! grep -q 'ExpectedServerName(' "$tls_caller"; then
        fail "$tls_caller does not route fingerprint verification through ExpectedServerName"
    fi
done

# 5. Large-text code editor layouts must disable automatic view-state parceling to prevent TransactionTooLargeException.
for layout in \
    NekoBox/app/src/main/res/layout/layout_subscription_config.xml \
    NekoBox/app/src/main/res/layout/layout_edit_config.xml; do
    if ! grep -q 'android:saveEnabled="false"' "$layout"; then
        fail "$layout TextProcessor is missing android:saveEnabled=\"false\""
    fi
done

# 6. All TLS protocol formatters must share the resolveEffectiveTlsInsecure choke point.
for fmt_file in \
    NekoBox/app/src/main/java/io/nekohasekai/sagernet/fmt/v2ray/V2RayFmt.kt \
    NekoBox/app/src/main/java/io/nekohasekai/sagernet/fmt/hysteria/HysteriaFmt.kt \
    NekoBox/app/src/main/java/io/nekohasekai/sagernet/fmt/tuic/TuicFmt.kt \
    NekoBox/app/src/main/java/moe/matsuri/nb4a/proxy/anytls/AnyTLSFmt.kt \
    NekoBox/app/src/main/java/io/nekohasekai/sagernet/fmt/juicity/JuicityFmt.kt; do
    if ! grep -q 'resolveEffectiveTlsInsecure(' "$fmt_file"; then
        fail "$fmt_file does not use resolveEffectiveTlsInsecure choke point"
    fi
done

if [[ "$failed" -eq 0 ]]; then
    echo "All structural anti-regression invariants passed."
fi
exit "$failed"
