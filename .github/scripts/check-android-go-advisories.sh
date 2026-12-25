#!/usr/bin/env bash
set -euo pipefail

apk_dir=${1:?APK directory required}
case "${2:?Provide the APK build kind (signed or unsigned)}" in
    signed) apk_suffix=.apk ;;
    unsigned) apk_suffix=-unsigned.apk ;;
    *) echo 'Invalid APK build kind; use signed or unsigned.' >&2; exit 2 ;;
esac
work_dir=$(mktemp -d)
trap 'rm -rf -- "$work_dir"' EXIT

# Inspect the exact shipped Go library, not every dependency from the
# standalone modules. A binary finding does not establish runtime reachability.
# Text mode is intentional: govulncheck's JSON output does not fail on findings.
GOBIN="$work_dir/bin" go install golang.org/x/vuln/cmd/govulncheck@v1.1.4
scanner="$work_dir/bin/govulncheck"
shopt -s nullglob
failed=0
for abi in arm64-v8a armeabi-v7a x86 x86_64; do
    apks=("$apk_dir"/*-"$abi$apk_suffix")
    if [[ "${#apks[@]}" -ne 1 ]]; then
        printf 'Expected one APK for %s, found %s.\n' "$abi" "${#apks[@]}" >&2
        exit 1
    fi

    lib="$work_dir/$abi-libgojni.so"
    unzip -p "${apks[0]}" "lib/$abi/libgojni.so" > "$lib"
    test -s "$lib"
    printf '\nScanning %s (%s)\n' "${apks[0]##*/}" "$abi"
    if ! timeout 120 "$scanner" -mode=binary -show=version "$lib"; then
        printf '%s Go advisory check failed.\n' "$abi" >&2
        failed=1
    fi
done

build_tags='with_conntrack,with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api,no_tailscale'
if [[ -f "NekoBox/libcore/go.mod" ]]; then
    printf '\nSource-mode advisory scan: NekoBox/libcore (shipped module graph)\n'
    if ! (cd NekoBox/libcore && timeout 180 "$scanner" -mode=source -show=version -tags="$build_tags" ./...); then
        printf 'NekoBox/libcore source-mode Go advisory check failed.\n' >&2
        failed=1
    fi
fi
exit "$failed"

