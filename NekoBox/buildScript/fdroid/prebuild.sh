#!/usr/bin/env bash
set -euo pipefail

bash buildScript/init/action/gradle.sh

# Build libcore
bash buildScript/lib/core.sh
