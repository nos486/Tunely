# Tunely

An Android app that keeps SSH tunnels and V2Ray connections open around the clock: it connects in the background, reconnects when the network changes, and starts again after the phone reboots.

## Features

- **V2Ray connections**: paste a `vless://`, `vmess://`, `trojan://` or `ss://` link (TCP, WebSocket, gRPC, HTTPUpgrade, XHTTP, mKCP; TLS and REALITY). Runs on [Xray-core](https://github.com/XTLS/Xray-core). With VPN on, every app goes through it, UDP included. A real ping through the server is checked every 30 seconds, and the core restarts if the server stops answering
- **Connect through** another saved connection: V2Ray over SSH (SSH connects first and the V2Ray server only has to be reachable from the SSH server, jump hosts included), or V2Ray over V2Ray. The VPN sits on top of the whole route
- Servers with password or SSH key login (OpenSSH, PEM, PKCS#8; RSA, ECDSA, Ed25519), optional passphrase
- Generate an Ed25519 key on the phone and copy the public key for `authorized_keys`
- Four kinds of forward per server
  - **Server → phone** (`-R`): a port on the server, such as 8080, stays open and reaches the phone
  - **Phone → server** (`-L`): a port on the phone reaches something next to the server
  - **SOCKS5 on server** (reverse dynamic, like `ssh -R 1080`): server clients exit through the phone's network
  - **SOCKS5 on phone** (`-D`): phone apps exit through the server
- **VPN mode** (per server): when the server connects, Tunely also starts an Android VPN so every app's traffic leaves from the server. DNS is resolved on the server too. Only TCP goes through (SSH carries no UDP), so apps that need UDP fall back to TCP or fail while the VPN is on
- Jump hosts (like `ssh -J a,b`): connect through other saved servers in order
- Always on: foreground service, keepalive, reconnect with backoff, instant reconnect on network change, start on boot, a 15-minute watchdog, Quick Settings tile
- Host key check: trusted on first use, blocked if it changes
- Logs screen, profile export/import (secrets left out), light and dark theme
- Passwords and keys are encrypted with a key held in Android Keystore and excluded from backups

## Get a build

APKs are built only for versions, so pushes to `main` don't use any CI time. To make one, either:

- open **Actions → Android CI → Run workflow**, type a version like `0.2.0`, and run it (the tag is created for you), or
- push a tag: `git tag v0.2.0 && git push origin v0.2.0`

That builds the APK and publishes it twice: as its own release (`v0.2.0`) and on the **debug** release, whose link never changes:

**[Download tunely-debug.apk](https://github.com/nos486/Tunely/releases/download/debug/tunely-debug.apk)** · [all releases](https://github.com/nos486/Tunely/releases)

Once installed, **Settings → Updates** checks that link and installs a newer version in place. Tags must look like `vMAJOR.MINOR.PATCH`; the app treats a higher number as newer.

Builds are signed with the fixed debug key in `app/debug.keystore`, so a newer build installs over an older one and keeps your servers. To use your own key, put it base64-encoded in the `DEBUG_KEYSTORE_BASE64` repository secret.

Pull requests still get a compile and unit-test check, without publishing anything.

## Server setup

Remote forwards only listen on the server's localhost unless `sshd` allows more. In `/etc/ssh/sshd_config`:

```
GatewayPorts clientspecified
AllowTcpForwarding yes
ClientAliveInterval 30
ClientAliveCountMax 3
```

Then `sudo systemctl restart ssh`, and open the port in the firewall if it must be public (`sudo ufw allow 8080/tcp`).

The `ClientAlive` lines matter: after the phone switches networks, the old session can hold port 8080 until the server drops it. Tunely retries the bind until the port is free.

## Keeping it alive on your phone

In Tunely's Settings, allow notifications, turn battery optimization off, and allow autostart on phones that have that setting (Xiaomi, Huawei, Oppo, Vivo, Samsung). See [dontkillmyapp.com](https://dontkillmyapp.com) for your phone.

## Build locally

JDK 17, the Android SDK and NDK, then:

```
git submodule update --init --recursive
./gradlew assembleDebug
```

The first build downloads Xray-core for Android ([AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite), LGPL-3.0) into `app/libs/` and checks its SHA-256. The version is pinned in `app/build.gradle.kts`.

VPN mode uses [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) (MIT), a submodule in `app/src/main/jni`, built by ndk-build.

## Tech

Kotlin, Jetpack Compose (Material 3), Xray-core, [JSch (mwiede fork)](https://github.com/mwiede/jsch) with BouncyCastle, kotlinx.serialization, WorkManager. Min Android 8.0 (API 26).
