package dev.q2i.spike;
import android.app.admin.*; import android.content.*; import android.util.Log;
public class Cmd extends BroadcastReceiver {
  @Override public void onReceive(Context c, Intent i) {
    DevicePolicyManager dpm = c.getSystemService(DevicePolicyManager.class);
    ComponentName a = new ComponentName(c, Admin.class);
    String op = i.getStringExtra("op");
    try {
      if ("postpone".equals(op)) dpm.setSystemUpdatePolicy(a, SystemUpdatePolicy.createPostponeInstallPolicy());
      else if ("window".equals(op)) dpm.setSystemUpdatePolicy(a, SystemUpdatePolicy.createWindowedInstallPolicy(180, 240));
      else if ("clear".equals(op)) dpm.setSystemUpdatePolicy(a, null);
      else if ("hide".equals(op)) Log.i("Q2I", "hide " + i.getStringExtra("pkg") + " -> " + dpm.setApplicationHidden(a, i.getStringExtra("pkg"), true));
      else if ("unhide".equals(op)) Log.i("Q2I", "unhide " + i.getStringExtra("pkg") + " -> " + dpm.setApplicationHidden(a, i.getStringExtra("pkg"), false));
      else if ("release".equals(op)) dpm.clearDeviceOwnerApp(c.getPackageName());
      Log.i("Q2I", "op " + op + " ok; policy=" + dpm.getSystemUpdatePolicy());
    } catch (Throwable t) { Log.e("Q2I", "op " + op + " failed: " + t); }
  }
}
