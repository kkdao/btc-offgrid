#!/usr/bin/env bash
# Puts RNode's firmware, changed for this app, in build/RNode_Firmware. That folder is only
# there once every step below has worked, so nothing else is ever built.
#
# The source is RNode 1.86, one commit of github.com/markqvist/RNode_Firmware (GPL-3.0). Its
# files are checked against SUM before patches/t-echo.patch is applied. The patch changes
# the T-Echo only:
#   - a radio that was never set up writes its own details at its first start, turns its
#     Bluetooth on and shows a pairing code, so that no computer is needed after an install;
#   - the sending power it is asked for is used. RNode itself leaves a T-Echo at 2 dBm;
#   - a paired phone can put other firmware on it by Bluetooth.
set -euo pipefail
cd "$(dirname "$0")"

URL=https://github.com/markqvist/RNode_Firmware.git
COMMIT=9b39b6ce5962007fafefc22034082f354eff3374
SUM=e3865b6cffc521520d442068381e6399a82d2c88b8ba1edfa35e9fc2470ff52c

rm -rf build/fetch build/unfinished build/RNode_Firmware
mkdir -p build/fetch build/unfinished
git init -q build/fetch
git -C build/fetch fetch -q --depth 1 --filter=blob:none "$URL" "$COMMIT"
git -C build/fetch checkout -q FETCH_HEAD -- ':(glob)*.h' ':(glob)*.cpp' ':(glob)*.ino' LICENSE
cp build/fetch/*.h build/fetch/*.cpp build/fetch/*.ino build/fetch/LICENSE build/unfinished/

cd build/unfinished
find . -type f | LC_ALL=C sort | xargs shasum -a 256 > ../source.sha256
got=$(shasum -a 256 < ../source.sha256 | cut -d' ' -f1)
if [ "$got" != "$SUM" ]; then
    echo "The RNode source is not the pinned one: $got" >&2
    exit 1
fi
patch -p1 -F0 -s < ../../patches/t-echo.patch

cd ..
mv unfinished RNode_Firmware
