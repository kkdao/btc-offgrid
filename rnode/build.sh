#!/usr/bin/env bash
# Builds build/t-echo.bin, the firmware, and build/t-echo.dat, what the radio's start-up
# program checks it against, after prepare.sh. Needs Linux on a 64 bit PC, curl and python3.
set -euo pipefail
cd "$(dirname "$0")"

CLI=1.5.1
CLI_SUM=28a8e119c498a25607821c36cb2dc49e8463941b261a0d99091baa7bc692dd2b
CORE=adafruit:nrf52@1.7.0
LIBRARIES=("GxEPD2@1.6.8" "Adafruit GFX Library@1.12.6" "Adafruit BusIO@1.17.4" "Crypto@0.4.0")

# Always the same folder, since the compiler can write its name into the file. mkdir fails when
# the folder is there, so only one this script made is ever removed.
OUT=$PWD/build
WORK=/tmp/btc-offgrid-rnode
mkdir "$WORK"
trap 'rm -rf "$WORK"' EXIT
cp -R "$OUT/RNode_Firmware" "$WORK/"
cd "$WORK"

curl -fsSL -o cli.tar.gz "https://github.com/arduino/arduino-cli/releases/download/v$CLI/arduino-cli_${CLI}_Linux_64bit.tar.gz"
echo "$CLI_SUM  cli.tar.gz" | sha256sum -c --quiet
tar -xzf cli.tar.gz arduino-cli

# Everything it downloads is checked against its own signed list, and stays in this folder.
cat > config.yaml <<YAML
directories:
  data: $WORK/data
  downloads: $WORK/downloads
  user: $WORK/user
board_manager:
  additional_urls: [https://adafruit.github.io/arduino-board-index/package_adafruit_index.json]
YAML
cli() { ./arduino-cli --config-file config.yaml "$@"; }
cli core update-index
cli lib update-index
cli core install "$CORE"
cli lib install --no-deps "${LIBRARIES[@]}"

# The compiler's last step makes a package too, so the tool for it has to be there already.
python3 -m venv venv
venv/bin/pip install -q adafruit-nrfutil==0.5.3.post16
export PATH="$WORK/venv/bin:$PATH"

# BOARD_MODEL 0x44 is the T-Echo.
cli compile --fqbn adafruit:nrf52:pca10056 --build-path "$WORK/out" \
    --build-property 'compiler.cpp.extra_flags="-DBOARD_MODEL=0x44"' RNode_Firmware

# 0x0052 is the radio's processor and 0x00B6 its Bluetooth part, S140 6.1.1. The start-up
# program of a radio with another one refuses the file.
adafruit-nrfutil dfu genpkg --dev-type 0x0052 --sd-req 0x00B6 \
    --application out/RNode_Firmware.ino.hex t-echo.zip
python3 -m zipfile -l t-echo.zip
python3 -m zipfile -e t-echo.zip package
cp package/RNode_Firmware.ino.bin "$OUT/t-echo.bin"
cp package/RNode_Firmware.ino.dat "$OUT/t-echo.dat"
