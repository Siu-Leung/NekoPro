#!/bin/bash
set -euo pipefail

source ./env_java.sh || true
source ../buildScript/init/env_ndk.sh

BUILD=".build"

rm -rf "$BUILD/android" \
  "$BUILD/java" \
  "$BUILD/javac-output" \
  "$BUILD/src"

if [ -z "${GOPATH:-}" ]; then
  GOPATH=$(go env GOPATH)
fi

export GOBIND=gobind-matsuri
export CGO_LDFLAGS="${CGO_LDFLAGS:+$CGO_LDFLAGS }-Wl,-z,max-page-size=16384"
"$GOPATH"/bin/gomobile-matsuri bind -v -androidapi 21 -cache "$(realpath "$BUILD")" -trimpath -ldflags='-s -w -extldflags=-Wl,-z,max-page-size=16384' -tags='with_conntrack,with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api,no_tailscale' .
rm -f libcore-sources.jar

proj=../app/libs
mkdir -p "$proj"
cp -f libcore.aar "$proj"
echo ">> install $(realpath "$proj")/libcore.aar"
bash ./build_mieru.sh
