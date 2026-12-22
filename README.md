# Tunely

An Android app that keeps SSH tunnels, V2Ray, OpenVPN, WireGuard, Cisco AnyConnect, L2TP and SSTP connections open around the clock: it connects in the background, reconnects when the network changes, and starts again after the phone reboots.

## Features

- **V2Ray connections**: paste a `vless://`, `vmess://`, `trojan://` or `ss://` link (TCP, WebSocket, gRPC, HTTPUpgrade, XHTTP, mKCP; TLS and REALITY). Runs on [Xray-core](https://github.com/XTLS/Xray-core). With VPN on, every app goes through it, UDP included. A real ping through the server is checked every 30 seconds, and the core restarts if the server stops answering
- **OpenVPN connections**: choose or paste an `.ovpn` file (with its certificates inside, or chosen together with it). UDP and TCP; username and password, certificates (also PKCS#12 and encrypted keys); tls-auth, tls-crypt and tls-crypt-v2; AES-GCM, ChaCha20-Poly1305, AES-CBC and Blowfish; several servers tried in turn. Not supported: `tap`, static keys, `fragment` and one-time codes. Tunely's own client, so it needs no other app and stacks with every other connection
- **Cisco AnyConnect and ocserv connections**: the server's address, a username and a password. One-time codes and other questions come up as a dialog, and a reconnect doesn't ask again while the session lasts. Groups, and ocserv's camouflage secret in the address (`https://host/?secret`). A server with a certificate of its own works once you accept that certificate. Runs over TLS only, so it stacks on everything, SSH too. Not supported: client certificates, single sign-on in a browser and Cisco's Host Scan
- **WireGuard and AmneziaWG connections**: choose or paste a `.conf` file, or paste a `wireguard://` link (with `reserved`, as for Cloudflare WARP). One server per file, IPv4 inside the tunnel. AmneziaWG's first version (`Jc`, `Jmin`, `Jmax`, `S1`, `S2`, `H1` to `H4`). It uses UDP, so it can't go through SSH
- **L2TP and L2TP/IPsec connections**: a server, a username and a password, and the IPsec pre-shared key if there is one (IKEv1; AES or 3DES). PAP, CHAP and MS-CHAPv2. It uses UDP, so it can go through V2Ray, OpenVPN or AnyConnect but not through SSH. Android no longer offers L2TP itself; an app can't send plain ESP, so the server must allow NAT traversal (UDP port 4500), as nearly all do
- **SSTP connections**: Microsoft's VPN over HTTPS, with a username and a password. Being one TCP connection, it stacks on everything
- PPTP isn't possible: it needs GRE packets, which Android lets no app send. A server that offers PPTP usually offers L2TP or SSTP too
- **Proxy or VPN, stacked in a chain**: start any connection as **Proxy** or as **VPN**. Each one started as Proxy offers a SOCKS5 proxy on `127.0.0.1` (for other apps too), and the next connection you start goes through it: for example SSH (Proxy), then V2Ray A (Proxy, through the SSH server), then V2Ray B (VPN, through V2Ray A). A connection started as VPN carries the whole phone and closes the chain until it stops. Stopping a connection stops the ones on top of it. After a reboot the chain comes back up to the first connection without "Start on boot"
- Servers with password or SSH key login (OpenSSH, PEM, PKCS#8; RSA, ECDSA, Ed25519), optional passphrase
- Generate an Ed25519 key on the phone and copy the public key for `authorized_keys`
- Four kinds of forward per server
  - **Server → phone** (`-R`): a port on the server, such as 8080, stays open and reaches the phone
  - **Phone → server** (`-L`): a port on the phone reaches something next to the server
  - **SOCKS5 on server** (reverse dynamic, like `ssh -R 1080`): server clients exit through the phone's network
  - **SOCKS5 on phone** (`-D`): phone apps exit through the server
- **VPN**: the Android VPN sends every app's traffic into the chain. DNS is resolved at the far end too. When the VPN connection is SSH, only TCP goes through (SSH carries no UDP); when it is any other kind, UDP works too. For the same reason an OpenVPN file with `proto udp` can go through V2Ray or another OpenVPN, but not through SSH
- **Android Auto works with the VPN on**: Android Auto itself always stays out of the VPN, because it can't reach the car from inside one. Maps, music and other apps on the car's screen still use the VPN. If Android's own "Block connections without VPN" is on for Tunely, turn it off: it cuts off every app outside the VPN
- **Global DNS server** (Settings → DNS server): pick which way the VPN's DNS goes. By default the far end of the chain resolves names. Or use your own servers, asked **through the whole chain**, **through the first connection only**, or **directly** from the phone's network outside the VPN. Servers can be plain DNS (`1.1.1.1`, `tcp://1.1.1.1`), DNS over HTTPS (`https://cloudflare-dns.com/dns-query`) or DNS over TLS (`tls://dns.google`), tried in order; answers are cached for their TTL. A test on the same screen looks a name up with the settings you entered
- **Per-connection DNS**: a connection can have DNS settings of its own (in its settings, under DNS); they apply while it holds the VPN, and the global ones apply otherwise. The globe in the top bar opens the global DNS settings
- **Iran without VPN** (on by default): while the VPN is on, traffic to Iranian addresses and domains goes straight out of the phone instead of through the chain, TCP and UDP. Lists: `geoip:ir` and `geosite:ir` from [Chocolate4U/Iran-v2ray-rules](https://github.com/Chocolate4U/Iran-v2ray-rules) (GPL-3.0); a copy ships with the app and Settings → Iran without VPN updates it (weekly by itself too, through the running chain if there is one)
- **Local network direct** (on by default): with the VPN on, 10.x, 172.16–31.x, 192.168.x, link-local and multicast addresses are left out of the VPN's routes, so devices at home are reached directly and never through the chain. Wireless display, casting and file sharing over Wi-Fi (Samsung, Xiaomi, Oppo, Vivo, Huawei and others) stay outside the VPN too. Google Cast and Quick Share run inside Google Play services, which stays in the VPN but may use the Wi-Fi network when it asks for it. Android allows that for all apps or none, so while this is on, any app that asks for a specific network can go around the VPN; turn it off to forbid that
- **A connection per app** (menu → Connection per app, or a connection's settings → Apps; Android 10+): while the VPN is on, chosen apps use a connection of their own, for example Instagram through one V2Ray server and the browser through another. Those connections run next to the chain, each connecting directly, and start and stop with the VPN. Every other app uses the connection started as VPN or, if you choose so, stays out of it. Apps can also be set to go direct. If an app's connection is down, its traffic is refused rather than sent another way. DNS and the direct rules (Iran, local network) apply to all apps in the VPN alike. Nothing changes until an app is chosen
- **Keyhan Enterprise VPN** (off by default: Settings → Keyhan VPN; only in builds that include Keyhan's libraries, see below): a section of its own, for people with a licence from their company. Until it is turned on it is hidden and nothing of it runs. Turning it off again disconnects it and gives its apps back to the VPN; the licence stays saved. Once on, choose the `.usf` licence file, type its password, connect. It runs for the whole phone, or next to V2Ray: start V2Ray as VPN, then choose which apps use Keyhan. Those apps get Keyhan's own DNS and reach the company's private addresses; the Iran and local network shortcuts don't apply to them. Codes the server asks for while signing in come up as a dialog. The licence and password are encrypted on the phone and never exported
- **IPv6 off** by default (Settings → Network): servers are reached over IPv4, the DNS server gives no IPv6 addresses, and IPv6 inside the VPN is refused at once so apps use IPv4
- **Start/stop button** at the bottom of the home screen: stops everything, or starts the last session again exactly as it was (same connections, order and modes)
- **Test all**: one tap on the home screen checks every connection directly from the phone (V2Ray: a real request through the server; the others: sign in and close) and shows the delay or the error on each row
- **Check IP**: one tap finds the address each connection comes out of and shows it on its row with the country's flag. A running connection is asked through its own proxy, the others are connected briefly and closed again. The last known IP stays until the next check. Asks Cloudflare (`1.1.1.1/cdn-cgi/trace`), then `api.country.is`, then `ipwho.is`
- Tapping a connection opens its settings, with Status and Delete at the top
- Jump hosts (like `ssh -J a,b`): connect through other saved servers in order
- Always on: foreground service, keepalive, reconnect with backoff, instant reconnect on network change, start on boot, a 15-minute watchdog, Quick Settings tile
- Host key check: trusted on first use, blocked if it changes
- **Export and import**: every connection exports as one `tunely://` link (copy or share it from the connection's page, or export all to a file). Add → Import from clipboard takes Tunely links, V2Ray and `wireguard://` links, base64 subscription lists and the text of an `.ovpn` or WireGuard file. Links include passwords, keys, V2Ray links and OpenVPN files, so keep them private
- Logs screen, light and dark theme
- Passwords and keys are encrypted with a key held in Android Keystore and excluded from backups

## Get a build

APKs are built only for versions, so pushes to `main` don't use any CI time. To make one, either:

- open **Actions → Android CI → Run workflow**, type a version like `0.2.0`, and run it (the tag is created for you), or
- push a tag: `git tag v0.2.0 && git push origin v0.2.0`

That builds the APK and publishes it twice: as its own release (`v0.2.0`) and on the **debug** release, whose link never changes:

**[Download tunely-debug.apk](https://github.com/nos486/Tunely/releases/download/debug/tunely-debug.apk)** · [all releases](https://github.com/nos486/Tunely/releases)

Once installed, **Settings → Updates** checks that link and installs a newer version in place. Tags must look like `vMAJOR.MINOR.PATCH`; the app treats a higher number as newer.

Builds are signed with the fixed debug key in `app/debug.keystore`, so a newer build installs over an older one and keeps your servers. To use your own key, put it base64-encoded in the `DEBUG_KEYSTORE_BASE64` repository secret.

To try a branch without releasing it, run the same workflow on it with the version left empty. The APK is on the run's page for 7 days, under **Artifacts**, and installs over the latest version.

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

VPN mode uses [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) (MIT), a submodule in `app/src/main/jni`, built by ndk-build together with `tunely-flows.c`, which tells the app which connection belongs to which app.

### Keyhan

Keyhan's libraries belong to Payam Pardaz. They are in `app/keyhan/`, for use in Tunely only, with the reader for its licence files. Without that folder everything else builds as usual and the Keyhan section is hidden:

```
app/keyhan/jniLibs/arm64-v8a/      libcore-api.so, libsaba.so
app/keyhan/jniLibs/armeabi-v7a/    libcore-api.so, libsaba.so
app/keyhan/java/                   app/tunely/keyhan/UsfReader.kt
```

Never add a licence file (`.usf`) to this repository.

If Keyhan's library doesn't run on a phone, only Keyhan is affected. If it crashes the app, Tunely starts again without it once, so V2Ray and SSH come back.

Keyhan's library makes the connection and expects to own the phone's VPN interface, which Tunely already uses. It gets a socket instead, and `jni/netstack` (built on lwIP) turns the IP packets on the other end into a SOCKS5 proxy like those of the other connections.

### Protocols that carry packets

OpenVPN (`openvpn/`), AnyConnect (`anyconnect/`), WireGuard (`wireguard/`), L2TP (`l2tp/`, over `ipsec/`) and SSTP (`sstp/`) are written in Kotlin and, like Keyhan, only carry IP packets. `tunnel/PacketLink.kt` puts `jni/netstack` in front of such a protocol, which gives it the SOCKS5 proxy every connection in the chain has; `tunnel/Transport.kt` makes it reach its server directly or through the proxy below. A new protocol implements `PacketClient` and gets a line in `tunnel/VpnLinks.kt`. Several can run at once.

## Tech

Kotlin, Jetpack Compose (Material 3), Xray-core, [JSch (mwiede fork)](https://github.com/mwiede/jsch) with BouncyCastle, kotlinx.serialization, WorkManager. Min Android 8.0 (API 26).
