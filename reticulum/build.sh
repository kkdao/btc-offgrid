#!/usr/bin/env bash
# Builds build/rnslink.aar, the library for the app, after prepare.sh. Needs Go, a JDK, the
# Android SDK and ANDROID_NDK_HOME.
set -euo pipefail
cd "$(dirname "$0")"

# One version of the compiler, so that the same source gives the same file.
NDK=29.0.14206865
if ! grep -qx "Pkg.Revision = $NDK" "${ANDROID_NDK_HOME:?}/source.properties"; then
    echo "ANDROID_NDK_HOME is not NDK $NDK" >&2
    exit 1
fi

mkdir -p build/bin
go build -o build/bin/ golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind
export PATH="$PWD/build/bin:$PATH"

# The same API level as minSdk in app/build.gradle.kts, and the same processors as its abiFilters.
gomobile bind -target=android/arm64,android/amd64 -androidapi 29 \
    -javapkg com.github.kkdao.btcoffgrid -trimpath \
    -ldflags "-s -w -buildid= -extldflags=-Wl,-z,max-page-size=16384" \
    -o build/rnslink.aar ./rnslink
