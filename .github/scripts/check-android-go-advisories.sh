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

repo_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
if [[ ! -f "$repo_root/NekoBox/libcore/go.mod" ]]; then
    echo "Expected $repo_root/NekoBox/libcore/go.mod for source-mode Go advisory scan." >&2
    exit 1
fi

build_tags='with_conntrack,with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api,no_tailscale'
ndk_candidates=()
[[ -n "${ANDROID_NDK_HOME:-}" ]] && ndk_candidates+=("$ANDROID_NDK_HOME")
[[ -n "${NDK:-}" ]] && ndk_candidates+=("$NDK")
for candidate_root in "${ANDROID_HOME:+${ANDROID_HOME}/ndk}" "$HOME/sdkroot/ndk"; do
    [[ -n "$candidate_root" && -d "$candidate_root" ]] || continue
    while IFS= read -r dir; do
        [[ -n "$dir" ]] && ndk_candidates+=("$dir")
    done < <(find "$candidate_root" -mindepth 1 -maxdepth 1 -type d | sort -rV)
done
ndk_cc=''
for candidate in "${ndk_candidates[@]}"; do
    [[ -d "$candidate/toolchains/llvm/prebuilt" ]] || continue
    found=$(find "$candidate/toolchains/llvm/prebuilt" \( -path '*/bin/aarch64-linux-android24-clang' -o -path '*/bin/aarch64-linux-android21-clang' \) 2>/dev/null | sort | head -n 1 || true)
    if [[ -n "$found" && -x "$found" ]]; then
        ndk_cc="$found"
        break
    fi
done
if [[ -z "$ndk_cc" ]]; then
    echo "Android NDK clang is required for GOOS=android CGO_ENABLED=1 source-mode advisory scan (set ANDROID_NDK_HOME or install NDK under ANDROID_HOME/ndk)." >&2
    exit 1
fi
scan_env=(GOOS=android GOARCH=arm64 CGO_ENABLED=1 "CC=$ndk_cc")

printf '\nSource-mode advisory scan: NekoBox/libcore (%s)\n' "${scan_env[*]}"
if ! (cd "$repo_root/NekoBox/libcore" && env "${scan_env[@]}" timeout 300 "$scanner" -mode=source -show=version -tags="$build_tags" ./...); then
    printf 'NekoBox/libcore source-mode Go advisory check failed.\n' >&2
    failed=1
fi
exit "$failed"

