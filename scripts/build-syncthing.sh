#!/usr/bin/env bash
# Builds Syncthing (version pinned in syncthing.version) for Android arm64 into
# app/src/main/jniLibs/arm64-v8a/libsyncthing.so, the way the Syncthing Android apps do.
# Needs: Go (any recent one; the toolchain Syncthing asks for is downloaded), Android NDK (ANDROID_NDK_HOME), git.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
VERSION="$(tr -d '[:space:]' < "$ROOT/syncthing.version")"
WORK="${SYNCTHING_SRC:-$ROOT/build/syncthing-src}"
OUT="$ROOT/app/src/main/jniLibs/arm64-v8a"
API=26
HOST="$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64"
CC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST/bin/aarch64-linux-android${API}-clang"
STRIP="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST/bin/llvm-strip"

rm -rf "$WORK"
git clone -q --depth 1 --branch "$VERSION" https://github.com/syncthing/syncthing "$WORK"
cd "$WORK"
# -checklinkname=0: needed by github.com/wlynxg/anet (network interfaces on Android) with Go >= 1.23.
GOTOOLCHAIN=auto CGO_ENABLED=1 EXTRA_LDFLAGS=-checklinkname=0 GOFLAGS=-buildvcs=false \
  BUILD_USER=synchrotron SOURCE_DATE_EPOCH=0 \
  go run build.go -goos android -goarch arm64 -cc "$CC" -version "$VERSION" -no-upgrade build
mkdir -p "$OUT"
"$STRIP" syncthing -o "$OUT/libsyncthing.so"
ls -lh "$OUT/libsyncthing.so"
