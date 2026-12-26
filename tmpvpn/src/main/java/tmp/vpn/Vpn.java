package tmp.vpn;
import android.app.*;
import android.content.Intent;
import android.util.Log;
public class Vpn extends android.net.VpnService {
    private android.os.ParcelFileDescriptor fd;
    @Override public int onStartCommand(Intent i, int f, int id) {
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("a", "a", NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this, "a").setSmallIcon(android.R.drawable.ic_lock_lock).setContentTitle("Probe").build());
        try { fd = new Builder().setSession("probe").addAddress("10.9.9.9", 32).addRoute("0.0.0.0", 0).establish(); } catch (Exception e) { Log.i("TMP", "probe failed " + e); }
        Log.i("TMP", "probe vpn up " + fd);
        return START_NOT_STICKY;
    }
    @Override public void onRevoke() {
        Log.i("TMP", "probe vpn revoked");
        try { fd.close(); } catch (Exception e) { }
        stopSelf();
    }
}
