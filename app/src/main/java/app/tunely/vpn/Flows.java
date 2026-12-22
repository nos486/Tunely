package app.tunely.vpn;

/**
 * Which app connection is behind each of the VPN engine's SOCKS connections (app/src/main/jni/tunely-flows.c,
 * built into the hev-socks5-tunnel library). The native methods are found by name, so names must not change.
 */
public final class Flows {
    private Flows() {}

    static {
        // TProxy loads the library; if it can't, the VPN never starts and nothing here is called.
        TProxy.loadError();
    }

    /** Starts or stops noting connections. False if it could not start. */
    public static native boolean track(boolean on);

    /**
     * The app connection behind the SOCKS connection that came from 127.0.0.1:[port], once; null if
     * there is none. Read it with AppFlow.parse.
     */
    public static native byte[] take(int port);
}
