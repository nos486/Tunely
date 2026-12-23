#!/bin/bash
# Builds Tunely on this Mac and puts it in Applications. Nothing has to be installed first.
#
#   mac/build.sh                                     builds the code next to this file
#   curl -fsSL <this file's address> | bash -s main  downloads the code of a branch, and builds that
#
# Keyhan is not in it: its small Linux can't be built on a Mac. The app from GitHub has it.
# Java, Gradle and what the build downloads stay in one folder, which can be deleted afterwards.
set -euo pipefail

work="$HOME/Library/Caches/TunelyBuild"

say() { printf '\n==> %s\n' "$*"; }
fail() { printf '\nError: %s\n' "$*" >&2; exit 1; }

get_java() {
    if [ ! -x "$work/jdk/Contents/Home/bin/jpackage" ]; then
        say "Downloading Java 21 (about 200 MB)"
        rm -rf "$work/jdk" "$work/jdk.new"
        mkdir "$work/jdk.new"
        curl -fL --retry 3 --progress-bar -o "$work/jdk.tar.gz" \
            "https://api.adoptium.net/v3/binary/latest/21/ga/mac/aarch64/jdk/hotspot/normal/eclipse"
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

main() {
    [ "$(uname -s)" = Darwin ] || fail "This builds the Mac app, so it has to run on a Mac."
    # Not "uname -m", which says Intel in a Terminal that runs under Rosetta.
    [ "$(sysctl -n hw.optional.arm64 2>/dev/null || true)" = 1 ] || fail "Tunely needs a Mac with Apple silicon."
    if pgrep -xq Tunely; then fail "Tunely is open. Quit it from its menu bar icon, then run this again."; fi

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
