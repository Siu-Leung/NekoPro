#!/bin/bash
set -euo pipefail

export ENV_NB4A=1

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../../.." && pwd)"
required_modules=(
  "$REPO_ROOT/sing-box/go.mod"
  "$REPO_ROOT/mihomo/go.mod"
  "$REPO_ROOT/libneko/go.mod"
)

for mod_file in "${required_modules[@]}"; do
  if [[ ! -f "$mod_file" ]]; then
    printf 'ERROR: Missing vendored Go module manifest: %s\n' "$mod_file" >&2
    exit 1
  fi
done

printf 'Verified vendored Go source trees in %s (sing-box, mihomo, libneko).\n' "$REPO_ROOT"
