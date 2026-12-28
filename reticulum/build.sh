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

# Go writes the folder it builds in into the library. Built always in this one, the file is the
# same on every computer and names nobody's home folder. mkdir fails when the folder is there,
# so only one this script made is ever removed.
OUT=$PWD/build
WORK=/tmp/btc-offgrid-rnslink
mkdir "$WORK"
trap 'rm -rf "$WORK"' EXIT
mkdir "$WORK/build"
cp -R go.mod go.sum rnslink "$WORK/"
cp -R build/reticulum-go "$WORK/build/"
cd "$WORK"

mkdir bin
go build -o bin/ golang.org/x/mobile/cmd/gomobile golang.org/x/mobile/cmd/gobind
export PATH="$WORK/bin:$PATH"

# The same API level as minSdk in app/build.gradle.kts, and the same processors as its abiFilters.
gomobile bind -target=android/arm64,android/amd64 -androidapi 29 \
    -javapkg com.github.kkdao.btcoffgrid -trimpath \
    -ldflags "-s -w -buildid= -extldflags=-Wl,-z,max-page-size=16384" \
    -o "$OUT/rnslink.aar" ./rnslink
