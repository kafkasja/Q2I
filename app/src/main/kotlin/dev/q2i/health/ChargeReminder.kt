package dev.q2i.health

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import dev.q2i.R

/**
 * Optional "unplug now" reminder (off by default). Q2I can't stop charging: Meta keeps the charge control, and the
 * battery's sysfs files are closed even to the shell. Shown once per time the headset is plugged in.
 */
object ChargeReminder {
    const val LEVEL_PCT = 80
    private const val PREFS = "q2i"
    private const val KEY_ON = "chargeReminder"
    private const val KEY_SHOWN = "chargeReminderShown"
    private const val CHANNEL = "battery"
    private const val NOTIFICATION_ID = 3

    fun isOn(context: Context): Boolean = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, false)

    fun setOn(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).putBoolean(KEY_SHOWN, false).apply()
    }

    fun canNotify(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
            context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true

    /** Called with every recorded battery change. Cheap: one SharedPreferences read unless something changes. */
    fun onBattery(context: Context, levelPct: Int, plugged: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ON, false)) return
        val shown = prefs.getBoolean(KEY_SHOWN, false)
        when {
            !plugged -> {
                if (shown) prefs.edit().putBoolean(KEY_SHOWN, false).apply()
                context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            }
            levelPct >= LEVEL_PCT && !shown -> {
                if (!canNotify(context)) return
                runCatching { show(context, levelPct) }
                    .onSuccess { prefs.edit().putBoolean(KEY_SHOWN, true).apply() }
                    .onFailure { Log.w("Q2I", "Charge reminder not shown", it) }
            }
        }
    }

    private fun show(context: Context, levelPct: Int) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Battery reminders", NotificationManager.IMPORTANCE_DEFAULT))
        val n = Notification.Builder(context, CHANNEL)
            .setContentTitle("Battery at $levelPct %")
            .setContentText("Unplug now to reduce battery wear. Q2I can't stop charging by itself.")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFICATION_ID, n)
    }
}
