package tmp.vpn;
import android.content.Intent;
public class Main extends android.app.Activity {
    @Override protected void onCreate(android.os.Bundle b) {
        super.onCreate(b);
        Intent ask = android.net.VpnService.prepare(this);
        android.util.Log.i("TMP", "probe vpn prepare=" + ask);
        if (ask != null) startActivityForResult(ask, 1); else go();
    }
    @Override protected void onActivityResult(int r, int code, Intent d) { if (code == RESULT_OK) go(); }
    private void go() { startForegroundService(new Intent(this, Vpn.class)); }
}
