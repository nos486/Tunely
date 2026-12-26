package tmp.vpn;
public class Main extends android.app.Activity {
    @Override protected void onCreate(android.os.Bundle b) {
        super.onCreate(b);
        android.util.Log.i("TMP", "probe vpn prepare=" + android.net.VpnService.prepare(this));
        startForegroundService(new android.content.Intent(this, Vpn.class));
    }
}
