package dev.q2i.spike;
import android.content.*; import android.os.SystemClock; import android.util.Log;
public class Boot extends BroadcastReceiver {
  @Override public void onReceive(Context c, Intent i) {
    Log.i("Q2I", "BOOT_COMPLETED uptimeMs=" + SystemClock.uptimeMillis());
    try { android.provider.Settings.Global.putInt(c.getContentResolver(), "adb_wifi_enabled", 1);
      Log.i("Q2I", "adb_wifi_enabled set -> " + android.provider.Settings.Global.getInt(c.getContentResolver(), "adb_wifi_enabled", -1));
    } catch (Throwable t) { Log.e("Q2I", "adb_wifi_enabled failed: " + t); }
    c.startForegroundService(new Intent(c, Watch.class).putExtra("launchNow", true));
  }
}
