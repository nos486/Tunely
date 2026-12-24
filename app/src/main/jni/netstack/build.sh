#!/bin/bash
# Builds the netstack as a library for the Mac app, or on Linux for its tests: build.sh <file>
# Android's build has it in ../Android.mk. TUNELY_KQUEUE=1 tries the Mac's event loop on Linux.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
lwip="$here/../hev-socks5-tunnel/third-part/lwip/src"
out="$1"
flags=(-O2 -fPIC -fvisibility=hidden -pthread)

if [ "$(uname -s)" = Darwin ]; then
    # Without this, cc opens a window that offers to install it.
    xcode-select -p > /dev/null 2>&1 || { echo "Apple's compiler is missing: xcode-select --install"; exit 1; }
    java="$JAVA_HOME/include/darwin"
    flags+=(-dynamiclib -arch arm64 -mmacosx-version-min=13.0 -DTUNELY_KQUEUE)
    after=()
else
    java="$JAVA_HOME/include/linux"
    flags+=(-shared)
    after=()
    if [ -n "${TUNELY_KQUEUE:-}" ]; then flags+=(-DTUNELY_KQUEUE -I/usr/include/kqueue) after=(-lkqueue); fi
fi

mkdir -p "$(dirname "$out")"
"${CC:-cc}" "${flags[@]}" -DFD_SET_DEFINED -DSOCKLEN_T_DEFINED \
    -I"$here/include" -I"$lwip/include" -I"$lwip/ports/include" -I"$JAVA_HOME/include" -I"$java" \
    "$here"/tunely-netstack.c "$here"/tunely-netstack-jni.c \
    "$lwip"/core/*.c "$lwip"/core/ipv4/*.c "$lwip"/core/ipv6/*.c \
    -o "$out" ${after[@]+"${after[@]}"}
