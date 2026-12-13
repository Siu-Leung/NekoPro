#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
source ../buildScript/init/env_ndk.sh

# Use the exact Mieru module pinned by libcore for the standalone client too.
case "$(uname -s)" in
  Darwin) host=darwin-x86_64 ;;
  Linux) host=linux-x86_64 ;;
  *) echo "Unsupported NDK host" >&2; exit 1 ;;
esac
build_client() {
  local abi=$1 arch=$2 target=$3
  local dir="../app/src/main/jniLibs/$abi"
  mkdir -p "$dir"
  GOOS=android GOARCH="$arch" CGO_ENABLED=1 \
    CC="$NDK/toolchains/llvm/prebuilt/$host/bin/${target}24-clang" \
    go build -trimpath -ldflags='-s -w -extldflags=-Wl,-z,max-page-size=16384' \
      -o "$dir/libmieru.so" github.com/enfein/mieru/v3/cmd/mieru
}
build_client arm64-v8a arm64 aarch64-linux-android
build_client armeabi-v7a arm armv7a-linux-androideabi
build_client x86_64 amd64 x86_64-linux-android
build_client x86 386 i686-linux-android
