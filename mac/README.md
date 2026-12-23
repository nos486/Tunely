# Tunely for the Mac

For Macs with Apple silicon, macOS 13 or newer.

| Folder | What it is |
| --- | --- |
| `app/` | The Mac app: a window and a menu bar icon on top of [`core`](../core), which it shares with the Android app |
| `keyhan/` | A sample that runs Keyhan's library on a Mac, not part of the app yet |

## What it does so far

- V2Ray and SSH connections, one on top of the other, as on Android. OpenVPN, WireGuard and the other packet protocols need `jni/netstack` built for the Mac first.
- **Connect this Mac** sets the SOCKS proxy in macOS's network settings, which Safari, Chrome and most apps follow. It is not a VPN: programs that ignore those settings go around it. What was set before comes back when the connection stops.
- **Proxy only** changes nothing on the Mac. Point a program at the address shown.
- V2Ray subscriptions, and rules for the sites of countries and services.

Saved connections are encrypted in `~/Library/Application Support/Tunely`, with a key in the login keychain.

## Build it

On a Mac, with nothing installed first: `mac/build.sh` gets Java, builds Tunely, puts it in Applications and opens it. Without the code at hand:

```
curl -fsSL https://raw.githubusercontent.com/nos486/tunely/main/mac/build.sh | bash -s main
```

Its downloads stay in `~/Library/Caches/TunelyBuild`, which can be deleted afterwards.

For development, with a JDK 21:

```
./gradlew :mac:test          # also on Linux; draws every page into mac/app/build/screens
./gradlew :mac:run
./gradlew :mac:packageDmg    # on a Mac only
```

The **Mac app** workflow does the same and keeps `Tunely.dmg` on the run's page. It isn't signed with an Apple developer account, so after copying Tunely to Applications, allow it once:

```
xattr -cr /Applications/Tunely.app
```
