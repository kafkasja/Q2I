package dev.q2i.spike;
import android.app.Activity; import android.os.Bundle; import android.os.SystemClock; import android.util.Log; import android.widget.TextView;
public class HomeActivity extends Activity {
  @Override protected void onCreate(Bundle b) { super.onCreate(b);
    Log.i("Q2I", "HOME onCreate uptimeMs=" + SystemClock.uptimeMillis());
    TextView t = new TextView(this); t.setTextSize(32); t.setPadding(40,40,40,40);
    t.setText("Q2I spike home\nuptime " + SystemClock.uptimeMillis() + " ms"); setContentView(t);
    startForegroundService(new android.content.Intent(this, Watch.class)); }
  @Override protected void onResume() { super.onResume(); Log.i("Q2I", "HOME onResume uptimeMs=" + SystemClock.uptimeMillis()); }
}
