package app.tunely.vpn;

/**
 * JNI binding for hev-socks5-tunnel (built from app/src/main/jni with PKGNAME=app/tunely/vpn, CLSNAME=TProxy).
 * The native library registers these methods by name in JNI_OnLoad, so names and signatures must not change.
 */
public final class TProxy {
    private TProxy() {}

    private static final Throwable loadError;

    static {
        Throwable err = null;
        try {
            System.loadLibrary("hev-socks5-tunnel");
        } catch (Throwable t) {
            err = t;
        }
        loadError = err;
    }

    /** Null when the native library loaded, otherwise why it could not. */
    public static Throwable loadError() {
        return loadError;
    }

    public static native boolean TProxyStartService(String configPath, int fd);

    public static native boolean TProxyStopService();

    public static native boolean TProxyIsRunning();

    /** tx packets, tx bytes, rx packets, rx bytes */
    public static native long[] TProxyGetStats();
}
