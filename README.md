<div align="center">

<img src="docs/logo.svg" width="96" alt="">

# Tunely

**V2Ray, SSH, OpenVPN, WireGuard and other VPN connections for Android that stay up around the clock.**<br>
Stack them, give each app its own, and let Tunely reconnect when the network drops or the phone restarts.

[![Latest release](https://img.shields.io/github/v/release/nos486/tunely?label=release&color=0E7490)](https://github.com/nos486/tunely/releases)
![Android 8.0 or newer](https://img.shields.io/badge/Android-8.0%2B-0E7490?logo=android&logoColor=white)
![Kotlin and Jetpack Compose](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-0E7490?logo=kotlin&logoColor=white)

**[Download the APK](https://github.com/nos486/tunely/releases/download/debug/tunely-debug.apk)** · **[Download for the Mac](https://github.com/nos486/tunely/releases/download/debug/tunely-mac.dmg)** · [All releases](https://github.com/nos486/tunely/releases) · [Screenshots](#screenshots) · [Get started](#get-started) · [Features](#features) · [Architecture](#architecture) · [Build](#build-it-yourself)

</div>

---

## Why Tunely

- **Tunnels inside tunnels.** Run V2Ray through an SSH server, or OpenVPN through V2Ray, as many layers as you need.
- **Each app takes its own path.** Instagram through one server, the browser through another, a banking app straight out.
- **Iranian sites skip the VPN.** Traffic to Iranian addresses and domains goes out directly, and so do the devices at home. Other countries, and services such as Google or Instagram, can go direct or through a connection of their own.
- **It stays connected.** Tunely reconnects as soon as the network changes, and comes back after a reboot.
- **Your secrets stay yours.** Passwords and keys are encrypted on the phone and left out of its backups.

## Screenshots

<div align="center">

**Android**

<img src="docs/screens/android-home.png" width="32%" alt="Tunely's home tab on Android: connected to Frankfurt through an SSH server, and a graph of the ways traffic takes: the VPN, a connection that one app has for itself, a server for some sites, and direct."> <img src="docs/screens/android-firewall.png" width="32%" alt="The Firewall tab: its switch, the parts Overview, Apps, Rules and Live, and how many apps and sites it limits."> <img src="docs/screens/android-app.png" width="32%" alt="What opens with a tap on an app: its last 7 days, and a choice of the VPN, direct, blocked or one connection.">

**Mac**

<img src="docs/screens/mac-home.png" width="49%" alt="Tunely on the Mac: the switches of the firewall and the VPN, and the graph of where traffic goes."> <img src="docs/screens/mac-live.png" width="49%" alt="The firewall's live requests on the Mac: each with its app, place, way and size.">

<img src="docs/screens/mac-firewall.png" width="49%" alt="The overview of the firewall on the Mac."> <img src="docs/screens/mac-connections.png" width="49%" alt="The VPN page on the Mac with the order of connections, in the light theme.">

</div>

## Architecture

<a href="docs/architecture.svg"><img src="docs/architecture.svg" width="100%" alt="Map of Tunely. Apps send traffic into the Android VPN, where a router splits it into four paths: a chain of nested tunnels, a connection of an app's own, the optional Keyhan VPN, or straight out for Iranian sites and the home network. Every protocol ends up as a local SOCKS5 proxy, reconnects by itself, and keeps its secrets encrypted on the phone."></a>

<details>
<summary><b>Where each part lives in the code</b></summary>
<br>

The code is in two parts. `core/` is what every system has in common: the connections, the saved data and what keeps them running. It has no Android in it, so a version for another system can use it as it is. `app/` is the Android app on top of it, and `core/src/main/java/app/tunely/Host.kt` lists what it brings: the VPN, Xray, notifications and safe storage.

Paths are under `core/src/main/java/app/tunely/` or, marked *app*, under `app/src/main/java/app/tunely/`. Native code is in `app/src/main/`.

| Part | Code | What it does |
| --- | --- | --- |
| VPN engine | *app* `vpn/TunelyVpnService.kt`, `jni/hev-socks5-tunnel` | Opens the Android VPN and turns its packets into SOCKS5 connections |
| Traffic router | `vpn/DnsFront.kt`, *app* `vpn/AppRouter.kt`, `jni/tunely-flows.c` | Finds the app behind each connection and picks its path |
| Requests of apps | `vpn/Requests.kt`, `vpn/Dump.kt`, `data/Filter.kt` | Notes what the apps you check connect to, blocks what you don't want, and writes pcap files |
| DNS | `vpn/DnsResolver.kt` | Plain DNS, DoH and DoT, with a cache |
| Ad blocker | `geo/AdBlock.kt` | The lists of names for ads, and the counts |
| Rules | `data/OwnRule.kt`, `geo/OwnRules.kt`, `data/SiteRules.kt`, `geo/GeoRules.kt`, `geo/GeoDat.kt` | Decides where your own lists of sites and IP ranges, and a country's or service's sites go; reads and updates the lists |
| Data usage | `data/Usage.kt`, *app* `vpn/AppMeter.kt`, `vpn/PhoneUsage.kt`, `jni/tunely-meter.c` | What each app uses now and used on each day. The VPN engine counts, and Android's own counts add what goes around the VPN; nothing polls while no screen shows it |
| Internet speed | *app* `service/SpeedMeter.kt` | The phone's speed and today's use, from the system's own counts, in the notification. Looks only while the screen is on |
| Another app's VPN | *app* `vpn/OtherVpn.kt`, `ui/OtherVpnUi.kt` | Notices it, narrows down whose it can be, and takes its place. Android tells when a VPN comes or goes, and it only listens while **Home** is on the screen |
| Keeping connections up | `service/TunnelRunner.kt`, *app* `service/TunnelService.kt` | Runs the chain, watches each connection and reconnects it |
| Protocols | `service/Link.kt`, `ssh/`, `xray/`, *app* `keyhan/` | One `Link` for each kind of connection |
| VPN protocols | `openvpn/`, `wireguard/`, `anyconnect/`, `ikev2/`, `l2tp/`, `sstp/`, with `ipsec/` and `ppp/` | Written in Kotlin. Each one is a `PacketClient` that signs in and carries IP packets |
| Packets to SOCKS5 | `tunnel/PacketLink.kt`, `tunnel/Transport.kt`, `jni/netstack` | Gives those protocols a local proxy, and takes them to their server directly or through the connection below |
| Storage | `data/Store.kt`, *app* `data/SecretBox.kt` | Saves settings and connections, encrypted |
| Screens | *app* `ui/` | Jetpack Compose, Material 3 |

</details>

## Get started

1. **Install it.** [Download the APK](https://github.com/nos486/tunely/releases/download/debug/tunely-debug.apk) and open it on the phone. That link always has the newest version, and **Settings → Updates** installs later ones in place.
2. **Add a connection.** Copy a V2Ray link and choose **Add → Import from clipboard**, choose an OpenVPN or WireGuard file, or add a server with its username and password.
3. **Start it.** Choose **VPN** to carry the whole phone, or **Proxy** to put the next connection on top of it.
4. **Let it run in the background.** See [Keep it alive on your phone](#keep-it-alive-on-your-phone).

## Features

### Connections

| | Add it with | Runs over | Carries UDP |
| --- | --- | --- | --- |
| **V2Ray** | A `vless://`, `vmess://`, `trojan://` or `ss://` link, or a subscription | TCP, WebSocket, gRPC, HTTPUpgrade, XHTTP, mKCP; TLS and REALITY | Yes |
| **SSH** | A password or a key (OpenSSH, PEM, PKCS#8; RSA, ECDSA, Ed25519), with a passphrase if it has one | SSH, through jump hosts if you like (`ssh -J a,b`) | No, SSH has no UDP |
| **OpenVPN** | An `.ovpn` file, chosen or pasted, with a username and password if it needs them | UDP or TCP | Yes |
| **WireGuard, AmneziaWG** | A `.conf` file, chosen or pasted, or a `wireguard://` link | UDP | Yes |
| **Cisco AnyConnect, ocserv** | An address, a username and a password | TLS | Yes |
| **IKEv2** | An address, with a username and password or a pre-shared key | UDP | Yes |
| **L2TP, L2TP/IPsec** | An address, a username and a password, and the pre-shared key if there is one | UDP | Yes |
| **SSTP** | An address, a username and a password | TLS | Yes |

Each one can go through any other, with one limit: SSH has no UDP, so a protocol that runs over UDP can't go through it. V2Ray links are run by [Xray-core](https://github.com/XTLS/Xray-core) and SSH by [JSch](https://github.com/mwiede/jsch). The rest are Tunely's own code and need no other app.

PPTP isn't possible: it needs GRE packets, which Android lets no app send. A server that offers PPTP usually offers L2TP or SSTP too.

<details>
<summary><b>What each VPN protocol supports</b></summary>
<br>

- **OpenVPN.** Certificates inside the file or chosen with it, PKCS#12 and encrypted keys; tls-auth, tls-crypt and tls-crypt-v2; AES-GCM, ChaCha20-Poly1305, AES-CBC and Blowfish; several servers tried in turn. Not supported: `tap`, static keys, `fragment` and one-time codes.
- **WireGuard.** One server per file, IPv4 inside the tunnel, and `reserved` as Cloudflare WARP uses it. AmneziaWG's first version (`Jc`, `Jmin`, `Jmax`, `S1`, `S2`, `H1` to `H4`).
- **AnyConnect and ocserv.** Groups, one-time codes in a dialog, and ocserv's camouflage secret in the address (`https://host/?secret`). A reconnect doesn't ask again while the session lasts. Not supported: DTLS, client certificates, single sign-on in a browser and Cisco's Host Scan.
- **IKEv2.** EAP-MSCHAPv2, or a pre-shared key for both sides. AES-GCM, AES-CBC and 3DES. Not supported: client certificates and EAP-TLS.
- **L2TP.** PAP, CHAP and MS-CHAPv2. IPsec with IKEv1, AES or 3DES.
- **IPsec, for IKEv2 and L2TP.** An app can't send plain ESP, so the server must allow NAT traversal (UDP port 4500), as nearly all do.
- **SSTP.** Microsoft's VPN over HTTPS, with crypto binding.

A server whose certificate isn't signed by a known authority works once you accept that certificate. If it changes later, the connection stops.

</details>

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

- **Connections → Order** shows the chain. Drag its connections into another order, add or take one out, and choose VPN or proxy for its end.
- Stopping a connection stops the ones on top of it.
- After a reboot the chain comes back up to the first connection without "Start on boot".
- The start/stop button on the home screen stops everything, or starts the last session again exactly as it was: same connections, order and modes.
- A connection that runs over UDP (WireGuard, IKEv2, L2TP, OpenVPN with `proto udp`, V2Ray with mKCP) can't go through SSH. Put V2Ray or another VPN below it instead.

</details>

### Routing

| | Default | What it does |
| --- | --- | --- |
| **Profiles** | One | Named sets of the choices below for apps, sites and addresses, with a switch at the top of the app |
| **Connection per app** | Off until you choose an app | Chosen apps use a connection of their own, go direct, or have no internet. Android 10 or newer |
| **Wi-Fi or mobile data only** | Off | An app or a connection uses only that network, and nothing without it. For apps, while the VPN is on and with Android 10 or newer |
| **Rules** | Iran goes direct | IP ranges and sites that you list, sites of a country, or a service such as Google or Instagram, go direct, through a connection of their own, or nowhere |
| **Data usage** | On | Which apps use the internet now, and what each used today and in the last 7 or 30 days. In the **Reports** tab. With Usage access, direct apps count too, also without a connection. Android 10 or newer |
| **Internet speed** | On | The phone's speed in the status bar, and what it sent and received today over mobile data and Wi-Fi, in the notification. Also without a connection. Android only |
| **Another VPN** | On | Says on **Home** when another app's VPN has the traffic, with a button that turns it off and connects Tunely. Android doesn't tell whose VPN it is, so the name is a guess and is shown as one. If the other one is set to always-on, that has to be changed in Android's settings first |
| **Everything without a rule** | Uses the VPN | Or goes direct, so that only what you list uses the VPN |
| **Local network direct** | On | Devices at home are reached directly, never through the chain |
| **DNS server** | Far end of the chain | Or your own servers, over plain DNS, DoH or DoT |
| **Ad blocker** | Off | Blocks ads and trackers in all apps, with a VPN and without one, and counts them. Without a VPN it needs Android 10 or newer. Android only |
| **IPv6** | Off | Servers are reached over IPv4, and apps are told at once to use IPv4 |

<details>
<summary><b>Profiles</b></summary>
<br>

A profile holds the way of each app, what all other apps do, and the rules for sites and addresses. For example, one for work and one where only a single app has internet. The switch is at the top of **Home** and **Firewall** on Android, and at the top of the sidebar on the Mac.

- What you change is saved in the profile in use. A running VPN follows a switch by itself.
- A new one starts empty, as a copy of the one in use, or with only the apps you choose: either only they have internet, or only they use the VPN.
- **All other apps** can use the VPN, go direct or be blocked. While they are blocked, Android's own parts still have internet, because they look up names for every app. Google Play services doesn't, so choose it as well if notifications stay away.
- Connections, the chain, DNS and the other settings are the same in all profiles.

</details>

<details>
<summary><b>Tunely on or off, and the firewall</b></summary>
<br>

On Android, the **Firewall** button at the top of **Home**, and the switch in the **Firewall** tab, turn Tunely itself on or off. The **VPN** button next to it connects the VPN. Tunely can be on without a VPN: then it is only a firewall. To connect turns Tunely on, to disconnect leaves it on, and turning it off ends everything.

The **Firewall** tab has four parts: **Overview** with what it does in numbers, the ad blocker and DNS, **Apps**, **Rules** for sites and addresses, and **Live** with the requests as they happen. Under **Apps** is what holds with the VPN and without it (Android 10 or newer):

- **Blocked** apps have no internet. With **All other apps** on **Blocked** it is the other way around: only the apps you choose have internet.
- **Wi-Fi only** apps never use mobile data. Right after the phone changes from Wi-Fi to mobile data, it takes the firewall a moment to follow.
- **Mobile data only** apps go over mobile data even while the phone is on Wi-Fi.
- **VPN only** apps go through a VPN connection or nowhere, also while you have the VPN off for all others. An app uses its own connection if you gave it one, and otherwise the one that **Connect** would start. That connection then stays on for them, which takes some battery. No rule sends such an app direct, and only the local network is reached without the VPN. While there is one, no app may go around the VPN on its own.
- The firewall uses Android's VPN for this, so Android asks for that permission and shows the VPN key while the firewall is on. Another VPN app that you start takes over from it.
- It only takes in the apps it has to stop at that moment, and nothing runs for them, so it costs practically no battery. With nothing to stop, the only app in it is one that has no internet permission anyway. Tunely only carries traffic for **VPN only** apps, and for **Mobile data only** apps on Wi-Fi, with mobile data switched on while they use the internet.
- **Newly installed apps** can be blocked at once, or a notification asks what to do with each. It has the buttons to allow or block the app.
- **Live** shows where apps connect to, and filters it: see below.
- Rules for sites, and connections for single apps, need the VPN.

While the firewall is on, Android's VPN stays up. To connect, disconnect or switch to another connection doesn't end it, and nothing goes out while a connection is starting: apps that use the VPN have no internet until it is there, or until you turn the VPN off. A connection that you start as a proxy leaves the firewall as it is.

</details>

<details>
<summary><b>Requests of an app</b></summary>
<br>

Under **Firewall → Live**, or with a tap on an app, you see what apps do on the internet while they do it (Android 10 or newer):

- **Show all requests live** lists every request of every app, with the VPN and without it. Or check only one app, which takes less battery.
- **Requests** has them one by one: the time, the port, the way it went (direct, the VPN or another connection) and whether it was blocked. Search them by app, site, address or port, show only the blocked, open or failed ones, or those that went one way, and pause the list to read it. **Places** lists every site and address with its number of requests and the data. How many there were, and how many were blocked, is counted for each day.
- Tap one to make a **filter**, for this app or for all: about the site, its whole domain, one address or a port. It can **block** it, **allow** it as an exception, or send it **direct**, through the **VPN**, or through **one connection**. A filter can also be typed in: `example.com:443`, a range such as `1.2.3.0/24`, `:25`, or `*` for everything, and only for TCP or UDP. To let an app go to a few places only, block `*` and allow these.
- Blocking holds with the VPN and without it, at once, also for connections that are open. Where a filter sends traffic holds while the VPN is on. All filters are in one list, under **Filters** and on the **Rules** page. A filter wins over the other rules, an app's own over those for all apps, and then the narrower one.
- **Save traffic to a file** writes a pcap file that Wireshark opens. Tunely carries streams rather than packets, so the packets in it are made again from what was sent: contents, order and times are real, packet sizes and the app's own address are not. It stops at 200 MB.
- Most apps encrypt what they send. Tunely doesn't break that, so you see where it goes, when and how much, but not what it says. Only plain HTTP can be read. Some sites are known only by address, and the address of a site that the VPN server looks up isn't known.
- Nothing is recorded until you ask for it. The list holds the last 3,000 requests, in memory only.
- An app that is checked passes through Tunely, which takes some battery. A direct app still uses your own internet meanwhile, but may notice a VPN. **Show all requests live** leaves the direct ones out unless you ask for them too. With **Local network direct**, devices at home aren't shown while a VPN is connected.

</details>

<details>
<summary><b>Connection per app</b></summary>
<br>

Tap an app under **Firewall → Apps**, in **Reports** or on **Home**, or choose apps in a connection's settings under **Apps**. The graph on **Home** shows which way each app goes, the one used last first. For direct apps, whose traffic Tunely doesn't see, that needs **Usage access**.

- These connections run next to the chain, each connecting directly, and start and stop with the VPN.
- Under **Firewall**, an app can be kept to **Wi-Fi only** or **Mobile data only**, whichever way it goes. A connection has the same choice in its settings. If the two disagree, the app has no internet, and its sheet says why.
- While you are on the other network, V2Ray and SSH connections run a second time for such an app. Other kinds allow one sign-in at a time, so there the app waits until the phone is on its network. Mobile data stays on next to Wi-Fi only while something needs it.
- Every other app uses the connection started as VPN or, if you choose so, stays out of it.
- Blocking an app, and keeping it to one network, also hold without a VPN: see **Firewall**.
- Tunely recognizes the Iranian apps on the phone and offers to send them all direct, under **Firewall → Apps**. The list of direct apps has them first too. Apps you install later are offered in the same way. Browsers, and other apps for Telegram, are left out.
- A page that an app shows inside itself goes the app's way. One that it opens in the browser is the browser's traffic and goes the browser's way.
- If an app's connection is down, its traffic is refused rather than sent another way.
- DNS, the rules and "Local network direct" apply to all apps in the VPN alike, except those using Keyhan.

</details>

<details>
<summary><b>Rules</b></summary>
<br>

Under **Firewall → Rules**, add a list of your own, with IP addresses, ranges such as `10.20.0.0/16` and sites such as `company.com`, or pick a country or a service. Then choose where it goes while the VPN is on: **direct**, the **VPN connection**, **a connection of its own**, or nowhere (**blocked**). The one rule there from the start sends Iran direct: every site under `.ir`, and the other Iranian sites and addresses in its list. It has a switch at the top.

- A rule's connection starts and stops with the VPN and runs next to the chain, connecting directly. If it is down, its sites are refused rather than sent another way.
- If two rules match, your own lists win over the others, and in them the narrowest range or longest name. A service wins over a country, and the narrower service wins (YouTube over Google).
- A list with IP ranges also holds for sites whose address is in them. A range of a local network, such as `192.168.5.0/24`, can go through a VPN too: that is how to reach a company's network.
- Iran, China and Russia have lists of their sites. Other countries are known by their domain ending, such as `.tr`, and by address. Addresses are only known when the DNS server is one of your own, so with DNS at the far end, their sites under names like `.com` are missed.
- A site asked for by its address, by a browser with a DNS server of its own for example, is known by the name in its first TLS message.
- With a DNS server of your own, names of sites that go direct are looked up on the phone's network, because some Iranian sites can only be found inside Iran.
- Iran's list ships with the app. The others are downloaded when you add the rule. All update weekly by themselves, through the running chain if there is one.

Iranian apps are known by their package name: it starts with `ir.`, is an Iranian domain backwards, or is in [arman-org/android-direct-apps](https://github.com/arman-org/android-direct-apps), a list that is downloaded weekly.

Iran's domains come from [bootmortis/iran-hosted-domains](https://github.com/bootmortis/iran-hosted-domains), other domains from [v2fly/domain-list-community](https://github.com/v2fly/domain-list-community), and addresses from [Loyalsoldier/geoip](https://github.com/Loyalsoldier/geoip).

</details>

<details>
<summary><b>Local network direct, casting and Android Auto</b></summary>
<br>

- 10.x, 172.16–31.x, 192.168.x, link-local and multicast addresses are left out of the VPN's routes.
- Wireless display, casting and file sharing over Wi-Fi (Samsung, Xiaomi, Oppo, Vivo, Huawei and others) stay outside the VPN too, unless you choose another way for one of them. Tapping such an app says so.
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
- **Use my DNS servers too** (Android) asks them, directly, also while Tunely is on without a VPN connection. Otherwise the network's own DNS server is used then. It is not used while some apps may only use the VPN, so that their names never go around it.
- A connection can have DNS settings of its own, which apply while it holds the VPN. The globe in the top bar opens the global ones.

</details>

<details>
<summary><b>Ad blocker</b></summary>
<br>

On Android, **Settings → Ad blocker** (also under **Firewall**) blocks the names that ads and trackers come from, for all apps.

- Without a VPN connection, only the names that apps look up go through Tunely, so it costs little battery. If the firewall has apps to stop at the same time, all traffic has to go through Tunely, which costs more.
- It counts the requests and the blocked ones, and shows which names were blocked most. A name can be allowed there.
- The lists are [HaGeZi's](https://github.com/hagezi/dns-blocklists) (GPL-3.0) and [PersianBlocker](https://github.com/MasterKia/PersianBlocker) (AGPL-3.0). They are downloaded when it is turned on, and every week.
- Ads that come from the same address as the rest of an app, as in YouTube, stay. So do ads in apps that go direct.
- With a host name set under Android's **Private DNS**, names don't come to Tunely. The page says so.

</details>

### Everyday tools

- **Test all** checks every connection directly from the phone and shows its delay or error. For V2Ray that is a real request through the server; for the others, signing in and closing.
- **Check IP** finds the address each connection comes out of and shows it with the country's flag. It asks Cloudflare (`1.1.1.1/cdn-cgi/trace`), then `api.country.is`, then `ipwho.is`.
- **Export and import** turns any connection into one `tunely://` link, or all of them into a file. Import also takes V2Ray and `wireguard://` links, base64 subscription lists, and the text of an `.ovpn` or WireGuard file. Exports include passwords and keys, so keep them private.
- **Quick Settings tile**, a logs screen, and light and dark themes.

### Always on

A foreground service holds the connections. They reconnect at once when the network changes, and otherwise retry after 2 seconds, then at longer gaps up to 60. A watchdog looks every 15 minutes in case Android killed the service, and connections with "Start on boot" return after a restart.

### Security

- Passwords and keys are encrypted with AES-256-GCM. The key is held in Android Keystore, and the data is left out of backups.
- An SSH server's host key is trusted on first use, and the connection is blocked if it changes. The same goes for a VPN server whose certificate you accepted.

### Keyhan Enterprise VPN

For people with a licence from their company. It is **off by default**: until you turn it on in **Settings → Keyhan VPN** it is hidden and nothing of it runs.

<details>
<summary><b>Using Keyhan</b></summary>
<br>

Choose the `.usf` licence file, type its password, and connect. Codes the server asks for while signing in come up as a dialog.

- It runs for the whole phone, or next to V2Ray: start V2Ray as VPN, then choose which apps use Keyhan.
- Those apps get Keyhan's own DNS and reach the company's private addresses. The rules for sites and the local network shortcut don't apply to them.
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

One release has both apps, with the same number. They are built only for versions, so pushes to `main` don't use any CI time. Pull requests get a compile and unit-test check, without publishing anything. To release, either:

- open **Actions → Android CI → Run workflow**, type a version like `0.2.0`, and run it (the tag is created for you), or
- push a tag: `git tag v0.2.0 && git push origin v0.2.0`

That publishes the APK twice: as its own release (`v0.2.0`), and on the **debug** release, whose link never changes. The Mac app is added to both when it is built, usually 10 to 30 minutes later. If GitHub has no Mac free, that part is queued again by itself for about two hours; after that, open the run and choose **Re-run failed jobs**. The APK is out already and stays as it is. Tags must look like `vMAJOR.MINOR.PATCH`; the apps treat a higher number as newer.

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
| [JSch (mwiede fork)](https://github.com/mwiede/jsch), with BouncyCastle | SSH, and the ciphers of the VPN protocols | BSD, MIT |
| [lwIP](https://savannah.nongnu.org/projects/lwip/) | Turning the packets of Keyhan and the VPN protocols into a proxy | BSD |
| [iran-hosted-domains](https://github.com/bootmortis/iran-hosted-domains) | Iranian domains | MIT |
| [android-direct-apps](https://github.com/arman-org/android-direct-apps) | Iranian apps; downloaded, not part of the app | GPL-3.0 |
| [domain-list-community](https://github.com/v2fly/domain-list-community) | Domains of services, China and Russia | MIT |
| [Loyalsoldier/geoip](https://github.com/Loyalsoldier/geoip) | Addresses of countries and services | CC BY-SA 4.0 |

The app itself is Kotlin with Jetpack Compose (Material 3), kotlinx.serialization and WorkManager.
