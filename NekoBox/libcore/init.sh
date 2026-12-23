#!/bin/bash
set -euo pipefail

chmod -R u+w .build 2>/dev/null || true
rm -rf .build 2>/dev/null || true

if [ -z "${GOPATH:-}" ]; then
    GOPATH=$(go env GOPATH)
fi

# Immutable gomobile input; never execute a moving branch or fetch @latest tools.
GOMOBILE_REPOSITORY="https://github.com/MatsuriDayo/gomobile.git"
GOMOBILE_COMMIT="17d6af34f6bd6d7e1e428e0c652c8b54a46bda4f"
GOMOBILE_STAMP="$GOPATH/bin/gomobile-matsuri.commit"
if [ ! -f "$GOPATH/bin/gomobile-matsuri" ] || [ ! -f "$GOPATH/bin/gobind-matsuri" ] || [ ! -f "$GOMOBILE_STAMP" ] || [ "$(cat "$GOMOBILE_STAMP")" != "$GOMOBILE_COMMIT" ]; then
    rm -rf gomobile
    git clone --no-checkout "$GOMOBILE_REPOSITORY" gomobile
    pushd gomobile >/dev/null
    git fetch --no-tags --depth=1 origin "$GOMOBILE_COMMIT"
    git checkout --detach --force "$GOMOBILE_COMMIT"
    test "$(git rev-parse HEAD)" = "$GOMOBILE_COMMIT"
    pushd cmd/gomobile >/dev/null
    go install -v
    popd >/dev/null
    pushd cmd/gobind >/dev/null
    go install -v
    popd >/dev/null
    popd >/dev/null
    rm -rf gomobile
    mv "$GOPATH/bin/gomobile" "$GOPATH/bin/gomobile-matsuri"
    mv "$GOPATH/bin/gobind" "$GOPATH/bin/gobind-matsuri"
    printf '%s\n' "$GOMOBILE_COMMIT" > "$GOMOBILE_STAMP"
fi

# NOTE: Do NOT run `gomobile init` here. In gomobile, `init` ignores GOBIND and runs
# `go install golang.org/x/mobile/cmd/gobind@latest`, which breaks commit pinning
# and drops an unpinned gobind binary into $GOPATH/bin. `libcore` uses no OpenAL
# support and only needs the fixed-commit gomobile-matsuri / gobind-matsuri binaries.
GOBIND_PATH="$GOPATH/bin/gobind-matsuri"
go version -m "$GOBIND_PATH" | grep -q "$GOMOBILE_COMMIT"
echo "Verified pinned gobind-matsuri built from $GOMOBILE_COMMIT"
