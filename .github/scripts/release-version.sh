#!/usr/bin/env bash
set -euo pipefail

version_name=${1:?APK version name required}
requested_tag=${2:-}
if [[ ! "$version_name" =~ ^Neko-Pro-([0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z]+([.-][0-9A-Za-z]+)*)?)$ ]]; then
    printf 'Invalid APK version name: %s\n' "$version_name" >&2
    exit 1
fi

expected_tag="v${BASH_REMATCH[1]}"
if [[ -z "$requested_tag" ]]; then
    printf '%s\n' "$expected_tag"
elif [[ "$requested_tag" == "$expected_tag" ||
        ( "$expected_tag" == *-* && "$requested_tag" == "test-$expected_tag" ) ]]; then
    printf '%s\n' "$requested_tag"
else
    printf 'Release tag %s does not match APK version %s (expected %s).\n' \
        "$requested_tag" "$version_name" "$expected_tag" >&2
    exit 1
fi
