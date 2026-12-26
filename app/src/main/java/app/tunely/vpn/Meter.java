package app.tunely.vpn;

/**
 * Counts what each app sends and receives through the VPN engine (app/src/main/jni/tunely-meter.c, built
 * into the hev-socks5-tunnel library). The native methods are found by name, so names must not change.
 */
public final class Meter {
    private Meter() {}

    static {
        // TProxy loads the library; if it can't, the VPN never starts and nothing here is called.
        TProxy.loadError();
    }

    /** Starts or stops counting. False if it could not start. */
    public static native boolean count(boolean on);

    /**
     * Waits for a new connection of an app. Its addresses go into [flow], which has AppFlow.SIZE bytes. Returns
     * the number to tell [owner], or -1 once counting is off.
     */
    public static native int next(byte[] flow);

    /** Connection [n] belongs to the app with this [uid]; -1 if that can't be told. */
    public static native void owner(int n, int uid);

    /** For each app since the process started: uid, bytes sent, bytes received, and when it was last used (seconds since 1970, or 0). */
    public static native long[] read();
}
