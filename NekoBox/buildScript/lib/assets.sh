#!/bin/bash

set -euo pipefail

DIR="${ASSETS_DIR:-app/src/main/assets/sing-box}"
mkdir -p "$DIR"
work=$(mktemp -d "$DIR/.download.XXXXXX")
trap 'rm -rf -- "$work"' EXIT

verify_cached_asset() {
  local xz_path=$1 expected_sha256=$2
  local actual_sha256=""
  if ! actual_sha256=$(xz -dc -- "$xz_path" 2>/dev/null | sha256sum | awk '{print $1}'); then
    return 1
  fi
  [[ "$actual_sha256" == "$expected_sha256" ]]
}

fetch_asset() {
  local name=$1 version=$2 sha256=$3
  local url="https://github.com/SagerNet/sing-$name/releases/download/$version/$name.db"
  if [[ -n "${ASSETS_URL_PREFIX:-}" ]]; then
    url="${ASSETS_URL_PREFIX}/$name-$version.db"
  fi
  if [[ -s "$DIR/$name.db.xz" && -f "$DIR/$name.version.txt" ]] &&
    [[ $(<"$DIR/$name.version.txt") == "$version" ]]; then
    if verify_cached_asset "$DIR/$name.db.xz" "$sha256"; then
      return 0
    fi
    printf 'WARN: Cached %s (%s) failed SHA-256/xz integrity check; removing corrupt cache and re-downloading.\n' "$name.db.xz" "$version" >&2
    rm -f -- "$DIR/$name.db.xz" "$DIR/$name.version.txt"
  fi
  printf 'Downloading %s %s\n' "$name" "$version"
  curl --fail --location --silent --show-error --retry 3 --max-time 90 \
    -o "$work/$name.db" "$url"
  printf '%s  %s\n' "$sha256" "$work/$name.db" | sha256sum -c
  xz -9 "$work/$name.db"
  verify_cached_asset "$work/$name.db.xz" "$sha256"
  printf '%s' "$version" > "$work/$name.version.txt"
}

# Pin public upstream assets so clean and repeated builds use the same rules.
fetch_asset geoip 20261212 093703c41bc539eefa0d6f70c20219166739608001716cc3ce746396e2ac63ed
fetch_asset geosite 20261216034132 3a9514e3af7f189df56be33f14d21e77309eb4b92affbe82e49a9148997a5147

shopt -s nullglob
for asset in "$work"/*; do
  mv -f -- "$asset" "$DIR/"
done
