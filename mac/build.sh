#!/bin/bash
# Builds Tunely on this Mac and puts it in Applications. Nothing has to be installed first.
#
#   mac/build.sh                                     builds the code next to this file
#   curl -fsSL <this file's address> | bash -s main  downloads the code of a branch, and builds that
#   ... | bash -s main ~/Downloads/keyhan-mac.zip    the same, with Keyhan
#
# Keyhan's small Linux can't be built on a Mac. The last file is where it comes from: the artifact
# keyhan-mac of the "Mac Keyhan sample" workflow, as downloaded or already unpacked.
# Java, Gradle and what the build downloads stay in one folder, which can be deleted afterwards.
set -euo pipefail

work="$HOME/Library/Caches/TunelyBuild"

say() { printf '\n==> %s\n' "$*"; }
fail() { printf '\nError: %s\n' "$*" >&2; exit 1; }

# The second one is for when the first refuses, which it does now and then.
java_from=(
    "https://api.adoptium.net/v3/binary/latest/21/ga/mac/aarch64/jdk/hotspot/normal/eclipse"
    "https://corretto.aws/downloads/latest/amazon-corretto-21-aarch64-macos-jdk.tar.gz"
)

get_java() {
    if [ ! -x "$work/jdk/Contents/Home/bin/jpackage" ]; then
        say "Downloading Java 21 (about 200 MB)"
        rm -rf "$work/jdk" "$work/jdk.new"
        mkdir "$work/jdk.new"
        curl -fL --retry 3 --progress-bar -o "$work/jdk.tar.gz" "${java_from[0]}" ||
            curl -fL --retry 3 --progress-bar -o "$work/jdk.tar.gz" "${java_from[1]}"
        tar -xzf "$work/jdk.tar.gz" -C "$work/jdk.new" --strip-components 1
        mv "$work/jdk.new" "$work/jdk"
        rm "$work/jdk.tar.gz"
    fi
    export JAVA_HOME="$work/jdk/Contents/Home"
}

get_code() {
    say "Downloading Tunely's code ($1)"
    rm -rf "$work/code"
    mkdir "$work/code"
    curl -fL --retry 3 --progress-bar -o "$work/code.tar.gz" "https://github.com/nos486/tunely/archive/refs/heads/$1.tar.gz"
    tar -xzf "$work/code.tar.gz" -C "$work/code" --strip-components 1
    rm "$work/code.tar.gz"
    code="$work/code"
}

# What app/src/main/jni/netstack is built with. GitHub's download of the code doesn't have it. The
# number is the one that the submodule hev-socks5-tunnel names.
get_lwip() {
    local at="$code/app/src/main/jni/hev-socks5-tunnel/third-part/lwip"
    [ -f "$at/src/core/tcp.c" ] && return
    if ! xcode-select -p > /dev/null 2>&1; then
        say "Without OpenVPN, WireGuard, AnyConnect, IKEv2, L2TP and SSTP: they need Apple's compiler. To have them, run xcode-select --install first."
        return
    fi
    mkdir -p "$at"
    curl -fL --retry 3 --progress-bar -o "$work/lwip.tar.gz" "https://github.com/heiher/lwip/archive/8115cd6150ab32500db3d4d8bd8ad7ec6648534c.tar.gz"
    tar -xzf "$work/lwip.tar.gz" -C "$at" --strip-components 1
    rm "$work/lwip.tar.gz"
}

# Puts Keyhan's part, from the file or folder $1, where the build looks for it.
get_keyhan() {
    say "Adding Keyhan from $1"
    local from pack found out="$code/mac/keyhan/out"
    from="$(mktemp -d "$work/keyhan.XXXXXX")"
    case "$1" in
        *.zip) ditto -x -k "$1" "$from" ;;
        *.tar.gz | *.tgz | *.tar) tar -xf "$1" -C "$from" ;;
        *) ditto "$1" "$from" ;;
    esac
    # The download is a zip with a tar.gz in it.
    pack="$(find "$from" -type f -name 'keyhan-mac.tar*' | head -1)"
    if [ -n "$pack" ]; then tar -xf "$pack" -C "$from"; fi
    found="$(find "$from" -type f -path '*/linux/kernel' | head -1)"
    found="${found%/linux/kernel}"
    [ -n "$found" ] && [ -f "$found/linux/initrd.gz" ] && [ -f "$found/keyhan-mac" ] || fail "Keyhan's files are not in $1."
    mkdir -p "$out/linux"
    cp "$found/linux/kernel" "$found/linux/initrd.gz" "$out/linux/"
    cp "$found/keyhan-mac" "$out/"
    # Or macOS refuses to start what came from a browser.
    xattr -cr "$out"
}

main() {
    [ "$(uname -s)" = Darwin ] || fail "This builds the Mac app, so it has to run on a Mac."
    # Not "uname -m", which says Intel in a Terminal that runs under Rosetta.
    [ "$(sysctl -n hw.optional.arm64 2>/dev/null || true)" = 1 ] || fail "Tunely needs a Mac with Apple silicon."
    if pgrep -xq Tunely; then fail "Tunely is open. Quit it from its menu bar icon, then run this again."; fi

    if [ $# -gt 1 ] && [ ! -e "$2" ]; then fail "There is no $2."; fi

    mkdir -p "$work"
    get_java
    local here="${BASH_SOURCE[0]:-}"
    if [ $# -gt 0 ]; then
        get_code "$1"
    elif [ -n "$here" ] && [ -f "$here" ]; then
        code="$(cd "$(dirname "$here")/.." && pwd)"
    else
        get_code main
    fi
    get_lwip
    if [ $# -gt 1 ]; then get_keyhan "$2"; fi

    say "Building Tunely (the first time takes several minutes)"
    # On demand: the Android app is left alone, so Android's tools aren't needed.
    # The input is closed because it may be this script.
    (cd "$code" && GRADLE_USER_HOME="$work/gradle" sh ./gradlew --no-daemon --configure-on-demand :mac:createDistributable < /dev/null) \
        || fail "The build failed. If it could not download something, turn on a VPN for the whole Mac and run this again."

    local built="$code/mac/app/build/compose/binaries/main/app/Tunely.app"
    codesign --verify --deep --strict "$built"
    "$built/Contents/app/resources/xray" version | head -1

    local apps=/Applications
    if [ ! -w "$apps" ]; then
        apps="$HOME/Applications"
        mkdir -p "$apps"
    fi
    rm -rf "$apps/Tunely.app"
    ditto "$built" "$apps/Tunely.app"
    say "Tunely is in $apps. Opening it."
    open "$apps/Tunely.app"
}

main "$@"
