# Tunely for the Mac

For Macs with Apple silicon, macOS 13 or newer.

| Folder | What it is |
| --- | --- |
| `app/` | The Mac app: a window and a menu bar icon on top of [`core`](../core), which it shares with the Android app |
| `keyhan/` | What runs Keyhan's library on a Mac: the small Linux, and a command that starts it, for the app or by hand |

## What it does so far

- The same connections as the Android app: V2Ray, SSH, OpenVPN, WireGuard and AmneziaWG, AnyConnect, IKEv2, L2TP, SSTP and Keyhan.
- **Connect this Mac** is a VPN for every program. macOS asks for an administrator's password the first time after Tunely opens. In Settings it can be the SOCKS proxy of macOS's network settings instead, which only some programs follow, but needs no password.
- **Proxy only** changes nothing on the Mac. Point a program at the address shown.
- Any number of proxies run next to each other and next to the VPN, each connecting directly. If something runs already, Tunely asks whether the next one goes directly or through it, so connections can still be stacked. Keyhan always goes directly.
- V2Ray subscriptions, and the Android app's rules: IP ranges and sites of your own, countries and services go through the VPN, through a connection of their own or direct. **Everything without a rule** can go direct too.
- **Another VPN**: Home says when another program's VPN has this Mac's traffic. If it is in macOS's own list of VPNs, a button turns it off and connects Tunely. One that isn't, such as OpenVPN run by hand, has to be turned off in its own app.
- Rules for apps: each through a connection of its own, through the VPN or direct. They need the VPN, not the proxy settings.
- **The same five pages as on Android**: Home, VPN, Firewall, Reports and Settings. Home has the switches of the firewall and the VPN, and the graph **Where traffic goes**: every way that traffic takes, with the apps that take it, live. A click on a way changes who takes it.
- **Order**: on the VPN page, the connections that the traffic goes through one after another. Drag them, add one or take one out.
- **Reports**: which apps use the internet now, and what each used by day. The counters are macOS's own, read with its `nettop` while the VPN is on or the firewall has something to do. What an app sends on the local network is in them too.
- **Firewall**, with the VPN and without it: see [below](#the-firewall).
- SSH with keys, port forwards and jump hosts.
- DNS at the far end, or your own servers over plain DNS, DoH or DoT.
- The address that sites see, the traffic, and a log for each connection.
- Tunely can open with the Mac, in the menu bar only.

## The firewall

It has a switch of its own, and stays on when the VPN is turned off. Its page has:

- **Apps**: blocked, only through the VPN, or all but the ones you choose; and what happens to newly installed apps.
- **Rules**: where sites, addresses, countries and services go, and **filters** for one site, address, range or port, of one app or of all: block, allow, direct, the VPN or one connection.
- **Live**: every request as it happens, with its app, place, protocol, way and size. Search it, show only some, click one to make a filter of it, or save the traffic as a pcap file.
- **Ad blocker** and **DNS server**, also without the VPN.

What macOS doesn't let it do: it works only while Tunely is open, and needs an administrator's password once after each start. It doesn't see the local network or what comes in from outside. Macs don't tell mobile data from Wi-Fi, so limits for those are only on Android.

For the battery, nothing runs while it has nothing to do. While it only has some apps to stop, all others go straight out over the network card. Only looking at everything, filters for all apps and blocked sites make all traffic pass through Tunely.

## How the VPN works

Apple keeps its VPN interface for apps signed with a paid account. Tunely makes a tunnel interface instead:

```
programs → utun (Xray, as root) → DnsFront (rules, DNS) → the connection's proxy → Outside (Xray tied to the network card) → server
```

Xray knows which program each connection comes from. A small Lua script that `vpn.sh` writes gives those of a known app a login with its number, and `DnsFront` picks the way by that: block it, a proxy, or direct. The firewall without a connection is the same tunnel, with nothing behind `DnsFront`; if only some apps matter then, the script sends all others out by itself.

`app/src/main/resources/vpn.sh` is the only part that runs as root. It starts Xray with a config of its own, sets the DNS server, takes a few known words and the paths of apps from a pipe, and puts everything back when Tunely ends, also after a crash. The VPN takes Tunely's own traffic too, so its connections leave through `Outside.kt`.

## OpenVPN, WireGuard and the others

These carry IP packets. `app/src/main/jni/netstack`, the same C code as in the Android app, turns them into a SOCKS proxy like those of the other connections. The build makes it into `libtunely-netstack.dylib`, with Apple's compiler and the submodule `hev-socks5-tunnel`. Without those the app is built without these protocols. `kqueue.h` stands in for Linux's epoll there. To try that on Linux, with `libkqueue-dev`: `TUNELY_KQUEUE=1 app/src/main/jni/netstack/build.sh <file>`.

## How Keyhan works

Its library exists for Android only, so the app runs it in the small Linux of [`keyhan/`](keyhan). That takes a Linux to build, so the app from the **Mac app** workflow has it, and one made by `build.sh` only when it is given the artifact `keyhan-mac` of the **Mac Keyhan sample** workflow.

Saved connections are encrypted in `~/Library/Application Support/Tunely`, with a key in the login keychain.

## Build it

On a Mac, with nothing installed first: `mac/build.sh` gets Java, builds Tunely, puts it in Applications and opens it. Without the code at hand:

```
curl -fsSL https://raw.githubusercontent.com/nos486/tunely/main/mac/build.sh | bash -s main
```

Its downloads stay in `~/Library/Caches/TunelyBuild`, which can be deleted afterwards.

For development, with a JDK 21 and `git submodule update --init --recursive`:

```
./gradlew :mac:test          # also on Linux; draws every page into mac/app/build/screens
./gradlew :mac:run
./gradlew :mac:dmg           # on a Mac only
```

The **Mac app** workflow does the same and keeps the dmg on the run's page. Such a test build is called `test-31`, after the run. Releases come from the **Android CI** workflow, which puts the dmg next to the APK, with the same version ([how](../README.md#build-it-yourself)).

The app isn't signed with an Apple developer account, so after copying Tunely to Applications, allow it once:

```
xattr -cr /Applications/Tunely.app
```

## Updates

The app looks at `mac.json` in the **debug** release a minute after it opens and every 12 hours, says when a newer version is out, and installs it from **Settings → Updates**. It downloads the dmg, checks its SHA-256, and puts the new app next to the old one. `app/src/main/resources/update.sh` swaps the two after Tunely has ended and opens the new one. What Tunely downloads itself needs no `xattr`.

A test build doesn't announce releases, but Settings offers the newest one.
