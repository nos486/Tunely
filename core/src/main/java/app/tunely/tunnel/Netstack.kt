package app.tunely.tunnel

/**
 * A SOCKS5 proxy on 127.0.0.1 whose connections leave as IP packets on a file descriptor
 * (jni/netstack). Keyhan, OpenVPN and the like carry packets, from a VPN interface they expect to
 * own; this gives them a socket that looks like one, so Tunely can keep the phone's only VPN for
 * itself and stack connections. Several can run at a time.
 */
object Netstack {
    init {
        // A Mac app has no folder for libraries that the system knows of, so it says where the file is.
        val file = System.getProperty("tunely.netstack")
        if (file != null) System.load(file) else System.loadLibrary("tunely-netstack")
    }

    /** Two connected packet sockets: { the tunnel's end, ours, inode of the tunnel's end }. */
    @JvmStatic external fun pair(): LongArray?

    /** Closes [fd] if it is still the socket with [inode], or in any case when that is 0. */
    @JvmStatic external fun release(fd: Int, inode: Long)

    /** Waits up to [timeoutMs] for a packet. Returns its length, 0 if none came, or -1 after [shutdown]. At most 2048 bytes. */
    @JvmStatic external fun read(fd: Int, buf: ByteArray, offset: Int, timeoutMs: Int): Int

    /** Sends one packet of up to 2048 bytes. Dropped if the queue is full. */
    @JvmStatic external fun write(fd: Int, buf: ByteArray, offset: Int, length: Int)

    /** Ends a [read] that is waiting on [fd]. */
    @JvmStatic external fun shutdown(fd: Int)

    /**
     * Starts a proxy on [port]. Names are looked up at [dns] through the tunnel, or at [directDns]
     * outside it if [dns] is empty. Returns an id for [stop] and [stats], or an errno value below 0.
     */
    @JvmStatic external fun start(fd: Int, address: String, mtu: Int, port: Int, dns: Array<String>, directDns: Array<String>): Int

    @JvmStatic external fun stop(id: Int)

    /** { bytes sent, bytes received } since the start, or null if [id] isn't running. */
    @JvmStatic external fun stats(id: Int): LongArray?
}
