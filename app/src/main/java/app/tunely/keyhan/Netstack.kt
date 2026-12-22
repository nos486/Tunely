package app.tunely.keyhan

/**
 * A SOCKS5 proxy on 127.0.0.1 whose connections leave as IP packets on a file descriptor
 * (jni/netstack). Keyhan's library only takes packets, from a VPN interface it expects to own;
 * this gives it a socket that looks like one, so Tunely can keep the phone's only VPN for itself.
 * One can run at a time.
 */
object Netstack {
    init {
        System.loadLibrary("tunely-netstack")
    }

    /** Two connected packet sockets: { the tunnel library's end, ours, inode of the library's end }. */
    @JvmStatic external fun pair(): LongArray?

    /** Closes [fd] if it is still the socket with [inode], or in any case when that is 0. */
    @JvmStatic external fun release(fd: Int, inode: Long)

    /** Starts the proxy on [port]. Names are looked up at [dns] through the tunnel, or at [directDns] outside it if [dns] is empty. */
    @JvmStatic external fun start(fd: Int, address: String, mtu: Int, port: Int, dns: Array<String>, directDns: Array<String>): Int

    @JvmStatic external fun stop()

    /** { bytes sent, bytes received } since the start. */
    @JvmStatic external fun stats(): LongArray?
}
