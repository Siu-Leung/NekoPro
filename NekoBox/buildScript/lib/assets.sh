#!/bin/bash

set -euo pipefail

DIR=app/src/main/assets/sing-box
mkdir -p "$DIR"
work=$(mktemp -d "$DIR/.download.XXXXXX")
trap 'rm -rf -- "$work"' EXIT

fetch_asset() {
  local name=$1 version=$2 sha256=$3
  if [[ -s "$DIR/$name.db.xz" && -f "$DIR/$name.version.txt" ]] &&
    [[ $(<"$DIR/$name.version.txt") == "$version" ]]; then
    return
  fi
  printf 'Downloading %s %s\n' "$name" "$version"
  curl --fail --location --silent --show-error --retry 3 --max-time 90 \
    -o "$work/$name.db" "https://github.com/SagerNet/sing-$name/releases/download/$version/$name.db"
  printf '%s  %s\n' "$sha256" "$work/$name.db" | sha256sum -c
  xz -9 "$work/$name.db"
  printf '%s' "$version" > "$work/$name.version.txt"
}

# Pin public upstream assets so clean and repeated builds use the same rules.
fetch_asset geoip 20261112 0da32148f688ba65c0c6b2e2e0b1e6261802534819545d6fd2e3c8e71322825e
fetch_asset geosite 20261127135030 16790c33c5b6de0724b7365559df5198e83cd6b3253130769d95992cdec959df

shopt -s nullglob
for asset in "$work"/*; do
  mv -f -- "$asset" "$DIR/"
done
