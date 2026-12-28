#!/usr/bin/env bash
# Puts the pinned Reticulum library, changed for this app, in build/reticulum-go. That folder is
# only there once every step below has worked, so nothing else is ever built.
#
# The source is one commit of github.com/thatSFguy/reticulum-go (MIT). Its files are checked
# against SUM before anything is changed. Then:
#   - everything that opens a network connection is left out, so the app has no such code;
#   - the table of stamp costs is taken out, overlay/rns/stamptab.go computes it;
#   - the patches in patches/ are applied and the files in overlay/ added.
set -euo pipefail
cd "$(dirname "$0")"

URL=https://github.com/thatSFguy/reticulum-go.git
COMMIT=ede7f092f4e8369c4355263826dc06a0c6b90eab
SUM=32c1827f278f0d94b2a905c7e6a0380eb07f4475269a088657ba5bcb30592ada

rm -rf build/fetch build/unfinished build/reticulum-go
mkdir -p build/fetch build/unfinished
git init -q build/fetch
git -C build/fetch fetch -q --depth 1 "$URL" "$COMMIT"
git -C build/fetch archive -o ../source.tar "$COMMIT" rns go.mod go.sum LICENSE
tar -xf build/source.tar -C build/unfinished

cd build/unfinished
find . -type f | LC_ALL=C sort | xargs shasum -a 256 > ../source.sha256
got=$(shasum -a 256 < ../source.sha256 | cut -d' ' -f1)
if [ "$got" != "$SUM" ]; then
    echo "The Reticulum source is not the pinned one: $got" >&2
    exit 1
fi

# The only files that import a network package, their tests, and one test that dials.
rm rns/tcp*.go rns/autointerface*.go rns/channel_interop_test.go
if grep -rnE '^\s*(import )?"(net|net/.*|os/exec|syscall|unsafe|C)"' --include='*.go' --exclude='*_test.go' rns; then
    echo "The Reticulum source still opens connections" >&2
    exit 1
fi

# The table and the comment on it, up to the brace that closes it.
awk '
    /^\/\/ stampTab is / { skip = 1 }
    !skip { print }
    skip && /^}$/ { skip = 0 }
' rns/stamps.go > ../stamps.go
if grep -q '0x200000000' ../stamps.go || ! grep -q '^func StampCostToFP' ../stamps.go; then
    echo "The stamp table is not where it was" >&2
    exit 1
fi
mv ../stamps.go rns/stamps.go

for patch in ../../patches/*.patch; do
    patch -p1 -F0 -s < "$patch"
done
cp ../../overlay/rns/*.go rns/

cd ..
mv unfinished reticulum-go
