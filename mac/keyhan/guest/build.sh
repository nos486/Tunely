#!/bin/bash
# Builds the small Linux that runs Keyhan: <out>/kernel and <out>/initrd.gz. Runs on Linux.
#
# Needs (Ubuntu 24.04): gcc-aarch64-linux-gnu linux-source-6.8.0 flex bison bc libssl-dev libelf-dev
# cpio default-jdk-headless (for jni.h). The kernel is kept in <out> and built only once.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../../.." && pwd)
out=${1:?usage: build.sh <out dir>}
mkdir -p "$out"
out=$(cd "$out" && pwd)
work=$out/work
cross=aarch64-linux-gnu-
libs=$root/app/keyhan/jniLibs/arm64-v8a
netstack=$root/app/src/main/jni/netstack
lwip=$root/app/src/main/jni/hev-socks5-tunnel/third-part/lwip
mkdir -p "$work"

if [ ! -f "$out/kernel" ]; then
    source=$work/linux-source-6.8.0
    [ -d "$source" ] || tar xf /usr/src/linux-source-6.8.0/linux-source-6.8.0.tar.bz2 -C "$work"
    export ARCH=arm64 CROSS_COMPILE=$cross
    make -s -C "$source" O="$work/kernel" KCONFIG_ALLCONFIG="$here/kernel.config" allnoconfig
    # allnoconfig drops what it can't have without a word.
    while IFS= read -r line; do
        grep -qxF "$line" "$work/kernel/.config" || { echo "kernel.config: $line did not take"; exit 1; }
    done < <(grep '=y' "$here/kernel.config")
    make -s -C "$source" O="$work/kernel" -j"$(nproc)" Image 2> "$work/kernel.log" || { tail -40 "$work/kernel.log"; exit 1; }
    cp "$work/kernel/arch/arm64/boot/Image" "$out/kernel"
fi

# zlib for Keyhan's library, which uses the copy Android has.
zlib=zlib-1.3.1
if [ ! -d "$work/$zlib" ]; then
    curl -fsSL -o "$work/$zlib.tar.gz" "https://github.com/madler/zlib/releases/download/v1.3.1/$zlib.tar.gz"
    echo "9a93b2b7dfdac77ceba5a558a580e74667dd6fede4585b91eefb60f03b72df23  $work/$zlib.tar.gz" | sha256sum -c --quiet
    tar xzf "$work/$zlib.tar.gz" -C "$work"
fi

java=$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")/include
fs=$work/root
rm -rf "$fs"
mkdir -p "$fs"/{lib,proc,dev,tmp}
cc=(${cross}gcc -O2 -Wall)

python3 "$here/bionic.py" ${cross}nm "$here/bionic.c" "$work" "$libs"/*.so
"${cc[@]}" -shared -fPIC -fno-builtin -I"$work" -o "$fs/lib/libc.so" "$here/bionic.c" "$work/bionic-stubs.S" \
    -Wl,-soname,libc.so,--version-script="$work/bionic.map"
"${cc[@]}" -w -shared -fPIC -o "$fs/lib/libz.so" "$work/$zlib"/{adler32,crc32,deflate,inffast,inflate,inftrees,trees,zutil}.c -Wl,-soname,libz.so
echo '#include <stdio.h>
int __android_log_write (int level, const char *tag, const char *text) { return fprintf (stderr, "%s: %s\n", tag, text); }' |
    "${cc[@]}" -shared -fPIC -x c - -o "$fs/lib/liblog.so" -Wl,-soname,liblog.so
for name in libm libdl; do # everything the library wants from these is in libc.so above
    "${cc[@]}" -shared -fPIC -x c /dev/null -o "$fs/lib/$name.so" -Wl,-soname,$name.so
done

# The proxy is the app's own, from app/src/main/jni. It can run several at once from pull request 22 on.
ids=()
grep -q 'tunely_netstack_stop (int id)' "$netstack/tunely-netstack.h" && ids=(-DNETSTACK_HAS_IDS)
"${cc[@]}" "${ids[@]}" -DFD_SET_DEFINED -DSOCKLEN_T_DEFINED -I"$java" -I"$java/linux" -I"$netstack" -I"$netstack/include" \
    -I"$lwip/src/include" -I"$lwip/src/ports/include" -o "$fs/init" "$here/agent.c" "$here/library.c" \
    "$netstack/tunely-netstack.c" "$lwip"/src/core/*.c "$lwip"/src/core/ipv4/*.c "$lwip"/src/core/ipv6/*.c

cp "$libs"/*.so "$fs/lib/"
sys=/usr/aarch64-linux-gnu/lib
cp -L $sys/ld-linux-aarch64.so.1 $sys/libc.so.6 $sys/libm.so.6 "$fs/lib/"
${cross}strip "$fs/init" "$fs/lib"/{libz,liblog,libm,libdl}.so "$fs/lib"/{libc.so.6,libm.so.6}
(cd "$fs" && find . | LC_ALL=C sort | cpio -o -H newc --quiet --owner=0:0 | gzip -9n) > "$out/initrd.gz"
ls -l "$out/kernel" "$out/initrd.gz"
