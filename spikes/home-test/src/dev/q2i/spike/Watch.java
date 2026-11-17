package dev.q2i.spike;
import android.app.*; import android.app.usage.*; import android.content.*; import android.os.*; import android.util.Log;
public class Watch extends Service {
  private final Handler h = new Handler(Looper.getMainLooper());
  private String last = ""; private long lastQuery;
  @Override public IBinder onBind(Intent i) { return null; }
  @Override public int onStartCommand(Intent i, int f, int id) {
    NotificationManager nm = getSystemService(NotificationManager.class);
    nm.createNotificationChannel(new NotificationChannel("w", "Q2I", NotificationManager.IMPORTANCE_MIN));
    startForeground(1, new Notification.Builder(this, "w").setContentTitle("Q2I active").setSmallIcon(android.R.drawable.ic_menu_view).build(),
        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
    lastQuery = System.currentTimeMillis() - 5000;
    if (i != null && i.getBooleanExtra("launchNow", false)) launch("boot");
    h.post(tick); return START_STICKY;
  }
  private final Runnable tick = new Runnable() { public void run() {
    UsageStatsManager u = getSystemService(UsageStatsManager.class);
    long now = System.currentTimeMillis(); UsageEvents ev = u.queryEvents(lastQuery, now); lastQuery = now;
    UsageEvents.Event e = new UsageEvents.Event();
    while (ev.hasNextEvent()) { ev.getNextEvent(e);
      if (e.getEventType() != UsageEvents.Event.ACTIVITY_RESUMED) continue;
      String p = e.getPackageName(); Log.i("Q2I", "resumed " + p + "/" + e.getClassName());
      boolean wasApp = !last.isEmpty() && !last.startsWith("com.oculus") && !last.startsWith("com.meta") && !last.equals(getPackageName()) && !last.startsWith("com.android");
      if (p.equals("com.oculus.vrshell") && wasApp) launch("returned from " + last);
      if (!p.startsWith("com.oculus.systemux")) last = p; }
    h.postDelayed(this, 500); } };
  private void launch(String why) {
    Log.i("Q2I", "launch (" + why + ") uptimeMs=" + SystemClock.uptimeMillis());
    try { startActivity(new Intent(this, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
    catch (Throwable t) { Log.e("Q2I", "launch failed: " + t); } }
}
