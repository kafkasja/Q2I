package dev.q2i.spike;
import android.content.*; import android.os.SystemClock; import android.util.Log;
public class Boot extends BroadcastReceiver {
  @Override public void onReceive(Context c, Intent i) {
    Log.i("Q2I", "BOOT_COMPLETED uptimeMs=" + SystemClock.uptimeMillis());
    c.startForegroundService(new Intent(c, Watch.class).putExtra("launchNow", true));
  }
}
