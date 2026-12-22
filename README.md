<div align="center">

<img src="docs/logo.svg" width="96" alt="">

# Tunely

**SSH tunnels and V2Ray connections for Android that stay up around the clock.**<br>
Stack them, give each app its own, and let Tunely reconnect when the network drops or the phone restarts.

[![Latest release](https://img.shields.io/github/v/release/nos486/tunely?label=release&color=0E7490)](https://github.com/nos486/tunely/releases)
![Android 8.0 or newer](https://img.shields.io/badge/Android-8.0%2B-0E7490?logo=android&logoColor=white)
![Kotlin and Jetpack Compose](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-0E7490?logo=kotlin&logoColor=white)

**[Download the APK](https://github.com/nos486/tunely/releases/download/debug/tunely-debug.apk)** · [All releases](https://github.com/nos486/tunely/releases) · [Get started](#get-started) · [Features](#features) · [Architecture](#architecture) · [Build](#build-it-yourself)

</div>

---

## Why Tunely

- **Tunnels inside tunnels.** Run V2Ray through an SSH server, or V2Ray through V2Ray, as many layers as you need.
- **Each app takes its own path.** Instagram through one server, the browser through another, a banking app straight out.
- **Iranian sites skip the VPN.** Traffic to Iranian addresses and domains goes out directly, and so do the devices at home.
- **It stays connected.** Tunely reconnects as soon as the network changes, and comes back after a reboot.
- **Your secrets stay yours.** Passwords and keys are encrypted on the phone and left out of its backups.

## Architecture

<a href="docs/architecture.svg"><img src="docs/architecture.svg" width="100%" alt="Map of Tunely. Apps send traffic into the Android VPN, where a router splits it into four paths: a chain of nested SSH and V2Ray tunnels, a connection of an app's own, the optional Keyhan VPN, or straight out for Iranian sites and the home network. Every protocol ends up as a local SOCKS5 proxy, reconnects by itself, and keeps its secrets encrypted on the phone."></a>

<details>
<summary><b>Where each part lives in the code</b></summary>
<br>

Paths are under `app/src/main/java/app/tunely/`, except the native code.

| Part | Code | What it does |
| --- | --- | --- |
| VPN engine | `vpn/TunelyVpnService.kt`, `jni/hev-socks5-tunnel` | Opens the Android VPN and turns its packets into SOCKS5 connections |
| Traffic router | `vpn/DnsFront.kt`, `vpn/AppRouter.kt`, `jni/tunely-flows.c` | Finds the app behind each connection and picks its path |
| DNS | `vpn/DnsResolver.kt` | Plain DNS, DoH and DoT, with a cache |
| Iran rules | `geo/IranRules.kt`, `geo/GeoDat.kt` | Reads and updates the address and domain lists |
| Keeping connections up | `service/TunnelService.kt`, `service/TunnelRunner.kt` | Runs the chain, watches each connection and reconnects it |
| Protocols | `service/Link.kt`, `ssh/`, `xray/`, `keyhan/` | One `Link` for each kind of connection |
| Storage | `data/Store.kt`, `data/SecretBox.kt` | Saves settings and connections, encrypted |
| Screens | `ui/` | Jetpack Compose, Material 3 |

</details>

## Get started

1. **Install it.** [Download the APK](https://github.com/nos486/tunely/releases/download/debug/tunely-debug.apk) and open it on the phone. That link always has the newest version, and **Settings → Updates** installs later ones in place.
2. **Add a connection.** Copy a V2Ray link and choose **Add → Import from clipboard**, or add an SSH server with its password or key.
3. **Start it.** Choose **VPN** to carry the whole phone, or **Proxy** to put the next connection on top of it.
4. **Let it run in the background.** See [Keep it alive on your phone](#keep-it-alive-on-your-phone).

## Features

### Connections

| | V2Ray | SSH |
| --- | --- | --- |
| **Add it with** | A `vless://`, `vmess://`, `trojan://` or `ss://` link, or a subscription | A password or a key (OpenSSH, PEM, PKCS#8; RSA, ECDSA, Ed25519), with a passphrase if it has one |
| **Runs over** | TCP, WebSocket, gRPC, HTTPUpgrade, XHTTP, mKCP; TLS and REALITY | SSH, through jump hosts if you like (`ssh -J a,b`) |
| **Carries** | TCP and UDP | TCP only, because SSH has no UDP |
| **Health check** | A real ping every 30 seconds; the core restarts if the server stops answering | Keepalive |
| **Built on** | [Xray-core](https://github.com/XTLS/Xray-core) | [JSch](https://github.com/mwiede/jsch) |

Tunely can also make an Ed25519 key on the phone, with the public key ready to copy into `authorized_keys`.

<details>
<summary><b>SSH port forwarding, in four directions</b></summary>
<br>

| Forward | Like | What it does |
| --- | --- | --- |
| **Server → phone** | `ssh -R` | A port on the server, such as 8080, stays open and reaches the phone |
| **Phone → server** | `ssh -L` | A port on the phone reaches something next to the server |
| **SOCKS5 on server** | `ssh -R 1080` | The server's clients exit through the phone's network |
| **SOCKS5 on phone** | `ssh -D` | The phone's apps exit through the server |

Forwards that listen on the server need a small change there: see [Server setup](#server-setup).

</details>

### The chain: Proxy or VPN

Start any connection as **Proxy** or as **VPN**.

- **Proxy** offers a SOCKS5 proxy on `127.0.0.1`, for other apps too. The next connection you start goes through it.
- **VPN** carries the whole phone, with DNS resolved at the far end. It closes the chain until it stops.

For example: SSH (Proxy), then V2Ray A (Proxy, through the SSH server), then V2Ray B (VPN, through V2Ray A).

<details>
<summary><b>How the chain behaves</b></summary>
<br>

- Stopping a connection stops the ones on top of it.
- After a reboot the chain comes back up to the first connection without "Start on boot".
- The start/stop button on the home screen stops everything, or starts the last session again exactly as it was: same connections, order and modes.
- A V2Ray link whose transport runs over UDP, such as mKCP, can't go through SSH. Put another V2Ray connection below it instead.

</details>

### Routing

| | Default | What it does |
| --- | --- | --- |
| **Connection per app** | Off until you choose an app | Chosen apps use a connection of their own, or go direct. Android 10 or newer |
| **Iran without VPN** | On | Iranian addresses and domains go straight out of the phone, TCP and UDP |
| **Local network direct** | On | Devices at home are reached directly, never through the chain |
| **DNS server** | Far end of the chain | Or your own servers, over plain DNS, DoH or DoT |
| **IPv6** | Off | Servers are reached over IPv4, and apps are told at once to use IPv4 |

<details>
<summary><b>Connection per app</b></summary>
<br>

Choose apps in **menu → Connection per app**, or in a connection's settings under **Apps**.

- These connections run next to the chain, each connecting directly, and start and stop with the VPN.
- Every other app uses the connection started as VPN or, if you choose so, stays out of it.
- If an app's connection is down, its traffic is refused rather than sent another way.
- DNS and the direct rules (Iran, local network) apply to all apps in the VPN alike, except those using Keyhan.

</details>

<details>
<summary><b>Iran without VPN</b></summary>
<br>

The lists are `geoip:ir` and `geosite:ir` from [Chocolate4U/Iran-v2ray-rules](https://github.com/Chocolate4U/Iran-v2ray-rules). A copy ships with the app. **Settings → Iran without VPN** updates it, and it updates weekly by itself, through the running chain if there is one.

</details>

<details>
<summary><b>Local network direct, casting and Android Auto</b></summary>
<br>

- 10.x, 172.16–31.x, 192.168.x, link-local and multicast addresses are left out of the VPN's routes.
- Wireless display, casting and file sharing over Wi-Fi (Samsung, Xiaomi, Oppo, Vivo, Huawei and others) stay outside the VPN too.
- Google Cast and Quick Share run inside Google Play services, which stays in the VPN but may use the Wi-Fi network when it asks for it. Android allows that for all apps or none, so while this is on, any app that asks for a specific network can go around the VPN. Turn it off to forbid that.
- **Android Auto works with the VPN on.** Android Auto itself always stays out of the VPN, because it can't reach the car from inside one. Maps, music and other apps on the car's screen still use the VPN. If Android's own "Block connections without VPN" is on for Tunely, turn it off: it cuts off every app outside the VPN.

</details>

<details>
<summary><b>DNS</b></summary>
<br>

By default the far end of the chain resolves names. In **Settings → DNS server** you can use your own servers instead, asked **through the whole chain**, **through the first connection only**, or **directly** from the phone's network outside the VPN.

| Kind | Example |
| --- | --- |
| Plain DNS | `1.1.1.1`, `tcp://1.1.1.1` |
| DNS over HTTPS | `https://cloudflare-dns.com/dns-query` |
| DNS over TLS | `tls://dns.google` |

- Servers are tried in order, and answers are cached for their TTL.
- A test on the same screen looks a name up with the settings you entered.
- A connection can have DNS settings of its own, which apply while it holds the VPN. The globe in the top bar opens the global ones.

</details>

### Everyday tools

- **Test all** checks every connection directly from the phone and shows its delay or error. For V2Ray that is a real request through the server; for SSH, signing in and closing.
- **Check IP** finds the address each connection comes out of and shows it with the country's flag. It asks Cloudflare (`1.1.1.1/cdn-cgi/trace`), then `api.country.is`, then `ipwho.is`.
- **Export and import** turns any connection into one `tunely://` link, or all of them into a file. Import also takes V2Ray links and base64 subscription lists. Exports include passwords and keys, so keep them private.
- **Quick Settings tile**, a logs screen, and light and dark themes.

### Always on

A foreground service holds the connections. They reconnect at once when the network changes, and otherwise retry after 2 seconds, then at longer gaps up to 60. A watchdog looks every 15 minutes in case Android killed the service, and connections with "Start on boot" return after a restart.

### Security

- Passwords and keys are encrypted with AES-256-GCM. The key is held in Android Keystore, and the data is left out of backups.
- An SSH server's host key is trusted on first use, and the connection is blocked if it changes.

### Keyhan Enterprise VPN

For people with a licence from their company. It is **off by default**: until you turn it on in **Settings → Keyhan VPN** it is hidden and nothing of it runs.

<details>
<summary><b>Using Keyhan</b></summary>
<br>

Choose the `.usf` licence file, type its password, and connect. Codes the server asks for while signing in come up as a dialog.

- It runs for the whole phone, or next to V2Ray: start V2Ray as VPN, then choose which apps use Keyhan.
- Those apps get Keyhan's own DNS and reach the company's private addresses. The Iran and local network shortcuts don't apply to them.
- Turning it off disconnects it and gives its apps back to the VPN. The licence stays saved.
- The licence and password are encrypted on the phone and never exported.
- If Keyhan's library doesn't run on a phone, only Keyhan is affected. If it crashes the app, Tunely starts again without it once, so V2Ray and SSH come back.
- It is only in builds that include Keyhan's libraries: see [Keyhan's libraries](#keyhans-libraries).

</details>

## Server setup

You only need this for SSH forwards that listen on the server. By default `sshd` opens them on the server's localhost only. In `/etc/ssh/sshd_config`:

```
GatewayPorts clientspecified
AllowTcpForwarding yes
ClientAliveInterval 30
ClientAliveCountMax 3
```

Restart it, and open the port in the firewall if it must be public:

```
sudo systemctl restart ssh
sudo ufw allow 8080/tcp
```

> [!NOTE]
> The `ClientAlive` lines matter. After the phone switches networks, the old session can hold port 8080 until the server drops it. Tunely retries until the port is free.

## Keep it alive on your phone

In Tunely's **Settings**:

1. Allow notifications.
2. Turn battery optimization off.
3. Allow autostart, on phones that have that setting (Xiaomi, Huawei, Oppo, Vivo, Samsung).

[dontkillmyapp.com](https://dontkillmyapp.com) has the steps for your phone.

## Build it yourself

You need JDK 17, the Android SDK and the NDK.

```
git clone --recursive https://github.com/nos486/tunely.git
cd tunely
./gradlew assembleDebug
```

The first build downloads Xray-core for Android into `app/libs/` and checks its SHA-256. The version is pinned in `app/build.gradle.kts`.

<details>
<summary><b>Release a version</b></summary>
<br>

APKs are built only for versions, so pushes to `main` don't use any CI time. Pull requests get a compile and unit-test check, without publishing anything. To release, either:

- open **Actions → Android CI → Run workflow**, type a version like `0.2.0`, and run it (the tag is created for you), or
- push a tag: `git tag v0.2.0 && git push origin v0.2.0`

That publishes the APK twice: as its own release (`v0.2.0`), and on the **debug** release, whose link never changes. Tags must look like `vMAJOR.MINOR.PATCH`; the app treats a higher number as newer.

To try a branch without releasing it, run the same workflow on it with the version left empty. The APK is on the run's page for 7 days, under **Artifacts**, and installs over the latest version.

</details>

<details>
<summary><b>Signing</b></summary>
<br>

Builds are signed with the fixed debug key in `app/debug.keystore`, so a newer build installs over an older one and keeps your servers. To use your own key, put it base64-encoded in the `DEBUG_KEYSTORE_BASE64` repository secret.

</details>

### Keyhan's libraries

Keyhan's libraries belong to Payam Pardaz. They are in `app/keyhan/`, for use in Tunely only, with the reader for its licence files. Without that folder everything else builds as usual and the Keyhan section is hidden:

```
app/keyhan/jniLibs/arm64-v8a/      libcore-api.so, libsaba.so
app/keyhan/jniLibs/armeabi-v7a/    libcore-api.so, libsaba.so
app/keyhan/java/                   app/tunely/keyhan/UsfReader.kt
```

Keyhan's library makes the connection and expects to own the phone's VPN interface, which Tunely already uses. It gets a socket instead, and `jni/netstack` turns the IP packets on the other end into a SOCKS5 proxy like those of the other connections.

> [!WARNING]
> Never add a licence file (`.usf`) to this repository.

## Built with

| Project | Used for | Licence |
| --- | --- | --- |
| [Xray-core](https://github.com/XTLS/Xray-core), through [AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite) | V2Ray connections | MPL-2.0, LGPL-3.0 |
| [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) | The VPN engine | MIT |
| [JSch (mwiede fork)](https://github.com/mwiede/jsch), with BouncyCastle | SSH | BSD, MIT |
| [lwIP](https://savannah.nongnu.org/projects/lwip/) | Turning Keyhan's packets into a proxy | BSD |
| [Iran-v2ray-rules](https://github.com/Chocolate4U/Iran-v2ray-rules) | Iranian addresses and domains | GPL-3.0 |

The app itself is Kotlin with Jetpack Compose (Material 3), kotlinx.serialization and WorkManager.
