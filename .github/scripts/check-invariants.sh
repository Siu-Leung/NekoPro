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

# 6. All TLS protocol formatters must share the resolveEffectiveTlsInsecure choke point (including external Hysteria 1).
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
if grep -nE 'if\s*\(\s*allowInsecure\s*==\s*true\s*\)\s*put\("insecure",\s*true\)' NekoBox/app/src/main/java/io/nekohasekai/sagernet/fmt/hysteria/HysteriaFmt.kt; then
    fail "HysteriaFmt.buildHysteria1Config bypasses resolveEffectiveTlsInsecure"
fi

# 7. Android libcore must never register Tor outbound and must register adapter.SecurityPolicy in every box constructor.
if grep -nE 'tor\.RegisterOutbound|protocol/tor' NekoBox/libcore/box_include.go; then
    fail "NekoBox/libcore/box_include.go must not register Tor outbound on Android"
fi
policy_registrations=$(grep -c 'MustRegister\[adapter\.SecurityPolicy\]' NekoBox/libcore/box.go || true)
box_new_calls=$(grep -c 'box\.New(' NekoBox/libcore/box.go || true)
if [[ "$policy_registrations" -lt "$box_new_calls" || "$policy_registrations" -lt 2 ]]; then
    fail "NekoBox/libcore/box.go must register fail-closed adapter.SecurityPolicy in every box.New constructor (found $policy_registrations vs $box_new_calls)"
fi

# 8. Public-IP SSRF guards must unconditionally reject zone-scoped IPv6 addresses.
if [[ "$(grep -c 'Zone() != ""' NekoBox/libcore/netsafe/netsafe.go || true)" -lt 2 ]]; then
    fail "NekoBox/libcore/netsafe/netsafe.go must reject Zone() != \"\" in both EmbeddedIPv4 and IsPublicUnicast"
fi
for ip_guard in \
    NekoBox/libcore/box_probe.go \
    sing-box/experimental/clashapi/server_resources.go \
    mihomo/component/updater/update_ui.go; do
    if ! grep -q 'Zone() != ""' "$ip_guard"; then
        fail "$ip_guard is missing IPv6 Zone() != \"\" rejection"
    fi
done

# 9. sing-box SSH outbound must fail closed when host_key is empty (never silent return nil).
if grep -nE -A5 'if len\(s\.hostKey\) == 0' sing-box/protocol/ssh/outbound.go | grep -q 'return nil'; then
    fail "sing-box/protocol/ssh/outbound.go silently accepts empty host_key"
fi

# 10. All subscription DNS inspection UI callers must route through SubscriptionFetchPlan.
for sub_ui in \
    NekoBox/app/src/main/java/io/nekohasekai/sagernet/ui/PrivateDnsDialogHelper.kt \
    NekoBox/app/src/main/java/io/nekohasekai/sagernet/ui/GroupSettingsActivity.kt; do
    if ! grep -q 'SubscriptionFetchPlan' "$sub_ui"; then
        fail "$sub_ui bypasses SubscriptionFetchPlan"
    fi
done

# 11. libneko/protect_server must not reintroduce unsafe reflect-based GetFdFromConn.
if grep -rn 'GetFdFromConn' libneko/protect_server/; then
    fail "libneko/protect_server contains unsafe reflection helper GetFdFromConn"
fi

# 12. Upgrade smoke script must pull SQLite WAL sidecars without live -shm and checkpoint configuration.db.
if ! grep -q 'sager_db}-wal' .github/scripts/check-android-upgrade.sh || ! grep -q 'db_path}-wal' .github/scripts/check-android-upgrade.sh || ! grep -q 'PRAGMA journal_mode=DELETE' .github/scripts/check-android-upgrade.sh; then
    fail ".github/scripts/check-android-upgrade.sh is missing WAL pull or DELETE journal_mode checkpoint"
fi

# 13. Advisory scanner must target GOOS=android for NekoBox/libcore source-mode scan.
if ! grep -q 'GOOS=android' .github/scripts/check-android-go-advisories.sh; then
    fail ".github/scripts/check-android-go-advisories.sh source-mode scan is missing GOOS=android"
fi

if [[ "$failed" -eq 0 ]]; then
    echo "All structural anti-regression invariants passed."
fi
exit "$failed"
