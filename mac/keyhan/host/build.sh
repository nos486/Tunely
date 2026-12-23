#!/bin/bash
# Builds the command on a Mac, next to the small Linux: build.sh <folder that holds linux/>
# Apple's command line tools are enough: xcode-select --install
set -euo pipefail

out=$(cd "$1" && pwd)
cd "$(dirname "$0")"
[ -f "$out/linux/kernel" ] && [ -f "$out/linux/initrd.gz" ] || { echo "No linux/kernel and linux/initrd.gz in $out" >&2; exit 1; }

swift build -c release
cp .build/release/keyhan-mac "$out/"
# macOS lets only a signed program with this entitlement start virtual machines.
codesign --force --sign - --entitlements keyhan-mac.entitlements "$out/keyhan-mac"
codesign --display --entitlements - "$out/keyhan-mac"
