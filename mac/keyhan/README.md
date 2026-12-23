# Keyhan on a Mac (sample)

A command for Macs with Apple silicon (macOS 13 or newer) that connects to Keyhan and offers it as a SOCKS5 proxy on `127.0.0.1:1085`. It is here to find out whether Keyhan works this way, before Tunely for the Mac is built around it.

```
./keyhan-mac [options] licence.usf
```

Every input the Keyhan library takes can be overridden; each defaults to what the licence file (or the sample) would send on its own, so none is needed for an ordinary run:

| option | what it sets | default |
| --- | --- | --- |
| `--port <n>` | SOCKS5 proxy port on this Mac | 1085 |
| `--device-id <hex>` | device id the server binds the licence to (up to 16 hex digits) | a random id kept per licence |
| `--user <n>` | user (account) id | from the licence file |
| `--client-port <n>` | Keyhan client port | from the licence file |
| `--address <ip>` | this computer's IPv4 inside the tunnel | the server assigns it |
| `--version <a.b.c.d>` | client version reported to the server | `6.11.1.44903` |
| `--manufacturer <s>` / `--model <s>` / `--os-version <s>` | the device the server is told about | `Apple` / `Mac` / `14` |

Keyhan's library exists for Android only. Its 64-bit file is ARM code, which Apple silicon runs as it is, but it needs Linux around it. So the command starts a very small Linux without a window (Apple's Virtualization framework, about 9 MB, 192 MB of memory) for as long as Keyhan is connected:

```
apps on the Mac → keyhan-mac (127.0.0.1:1085) → vsock → agent → netstack → Keyhan's library → Keyhan's server
```

| Folder | What it is |
|---|---|
| `guest/` | The small Linux. `agent.c` is its only program, `library.c` plays the Java side for the library, `bionic.c` stands in for Android's libc. The proxy is the app's own `app/src/main/jni/netstack` |
| `host/` | The Mac command, in Swift |

Keyhan's libraries are used unchanged, from `app/keyhan/`.

## Build

`guest/build.sh <out>` on Linux, then `guest/test.py <out>` to boot it in QEMU with a made-up licence. On a Mac, put the result in a folder named `linux` and run `host/build.sh <the folder that holds linux>`: it builds the command there and signs it. The **Mac Keyhan sample** workflow does all of it and keeps the result on the run's page.

## Limits

TCP only. It does not send the whole Mac's traffic, only that of apps set to use the proxy.

What it keeps, in `~/Library/Application Support/Tunely/Keyhan sample`: a random number for this computer, and the address and servers Keyhan's server gave. Never the password or the licence.
