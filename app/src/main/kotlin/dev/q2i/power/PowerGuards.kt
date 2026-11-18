package dev.q2i.power

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import dev.q2i.MainActivity
import dev.q2i.R
import dev.q2i.container
import dev.q2i.core.AdbClients
import dev.q2i.core.AndroidSaverIo
import dev.q2i.core.InstallSession
import dev.q2i.core.InstallSessions
import dev.q2i.core.KeepAwake
import dev.q2i.core.KeepAwakeEnd
import dev.q2i.core.KeepAwakePolicy
import dev.q2i.core.LogBy
import dev.q2i.core.LogEntry
import dev.q2i.core.LogKind
import dev.q2i.core.PowerAction
import dev.q2i.core.PowerGuardConfig
import dev.q2i.core.PowerGuardStore
import dev.q2i.core.PowerOffDecision
import dev.q2i.core.PowerSaving
import dev.q2i.core.RadioIo
import dev.q2i.core.SleepContext
import dev.q2i.core.SleepGuard
import dev.q2i.core.SleepGuardPolicy
import dev.q2i.footprint.WirelessKeeper
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Downloads Q2I can see: [count] null = couldn't tell. [labels]: the apps' names where known. */
data class Downloads(val count: Int?, val labels: List<String> = emptyList(), val progress: Float? = null)

/**
 * The app side of the three power features: the 45 fps check, keep-awake for downloads and the sleep guard.
 * Core holds the rules ([SleepGuardPolicy], [KeepAwakePolicy]) and the journalled changes; this object wires them to
 * Android: the bridge, alarms, the screen broadcasts (through [PowerGuardService]) and notifications.
 *
 * Wi-Fi off while asleep, and how Q2I gets it back (the bridge normally runs over Wi-Fi):
 * 1. Screen off: [PowerGuardService] notes the sleep and sets two alarms (settle 5 min, power off after N h).
 * 2. Settle alarm, still asleep: Q2I connects, checks that adbd also listens on 127.0.0.1:5555 (works without
 *    Wi-Fi), that no download runs and no computer is connected, journals, then Bluetooth off, Wi-Fi off (last).
 *    Android switches wireless debugging off together with Wi-Fi; the journal remembers it was on.
 * 3. Screen on: alarms cancelled; Q2I connects over 127.0.0.1:5555, turns Wi-Fi and Bluetooth back on, waits for
 *    Wi-Fi to connect and switches wireless debugging back on, so the usual connection works again.
 * 4. Power off: Wi-Fi and Bluetooth are turned back on first (both survive a restart), then `svc power shutdown`.
 * If Q2I can't get Wi-Fi back (port 5555 closed), the journal stays, a notification and a Home card say so, and Q2I
 * tries again at every wake and every open. Without port 5555 open, Wi-Fi is never turned off.
 */
object PowerGuards {
    const val TAG = "Q2I.Power"
    private const val PREFS = "q2i"
    private const val KEY_SLEEP_ID = "powerSleepId"
    private const val KEY_POWER_OFF_AT = "powerOffAtMs"
    private const val KEY_SAVER_KEPT = "powerSaverKeptOn"
    private const val ALERT_CHANNEL = "power_alert"
    private const val ALERT_ID = 31
    private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"

    const val ACTION_SETTLE = "dev.q2i.power.SETTLE"
    const val ACTION_POWER_OFF = "dev.q2i.power.POWER_OFF"
    const val EXTRA_SLEEP_ID = "sleepId"

    /** Meta's Power page first, then Android's battery saver page and settings (Meta relays them). */
    val POWER_SETTINGS = listOf(
        "com.oculus.action.POWER_SETTINGS",
        "android.settings.BATTERY_SAVER_SETTINGS",
        "com.oculus.action.SETTINGS",
        Settings.ACTION_SETTINGS,
    )

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---- core objects

    @Volatile private var storeRef: PowerGuardStore? = null

    fun store(ctx: Context): PowerGuardStore = storeRef ?: synchronized(this) {
        storeRef ?: ctx.container.store.let { PowerGuardStore(it.dir, it.mirrorDir) }.also { storeRef = it }
    }

    fun config(ctx: Context): PowerGuardConfig = store(ctx).read().config

    fun powerSaving(ctx: Context): PowerSaving {
        val c = ctx.container
        return PowerSaving(c.bridge, store(ctx), saverIo(ctx), c.store.log, c.clock)
    }

    fun keepAwake(ctx: Context): KeepAwake {
        val c = ctx.container
        return KeepAwake(c.bridge, store(ctx), c.store.log, c.clock)
    }

    fun sleepGuard(ctx: Context): SleepGuard {
        val c = ctx.container
        return SleepGuard(c.bridge, store(ctx), radios(ctx), c.store.log, c.clock)
    }

    fun radios(ctx: Context): RadioIo {
        val app = ctx.applicationContext
        return object : RadioIo {
            override fun wifiOn(): Boolean? = runCatching { app.getSystemService(WifiManager::class.java)?.isWifiEnabled }.getOrNull()

            // bluetooth_on: 0 off, 1 on, 2 on (airplane mode); readable by any app, no Bluetooth permission needed.
            override fun bluetoothOn(): Boolean? {
                val adapter = runCatching { app.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled }.getOrNull()
                if (adapter != null) return adapter
                val v = Settings.Global.getInt(app.contentResolver, Settings.Global.BLUETOOTH_ON, -1)
                return if (v < 0) null else v > 0
            }
        }
    }

    private fun saverIo(ctx: Context): AndroidSaverIo {
        val app = ctx.applicationContext
        return object : AndroidSaverIo {
            override fun isOn(): Boolean? = runCatching { app.getSystemService(PowerManager::class.java)?.isPowerSaveMode }.getOrNull()
            override fun put(on: Boolean): Boolean = try {
                Settings.Global.putInt(app.contentResolver, "low_power", if (on) 1 else 0)
            } catch (e: SecurityException) {
                false
            }
        }
    }

    fun boot(ctx: Context): Int = Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1)

    fun interactive(ctx: Context): Boolean = ctx.getSystemService(PowerManager::class.java)?.isInteractive ?: true

    private fun plugged(ctx: Context): Boolean {
        val i = ContextCompat.registerReceiver(ctx.applicationContext, null, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        return (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    }

    private fun adbWifiOn(ctx: Context): Boolean = Settings.Global.getInt(ctx.contentResolver, ADB_WIFI_ENABLED, 0) == 1

    // ---- "I want battery saver on"

    fun saverKeptOn(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_SAVER_KEPT, false)

    fun setSaverKeptOn(ctx: Context, kept: Boolean) {
        if (saverKeptOn(ctx) != kept) prefs(ctx).edit { putBoolean(KEY_SAVER_KEPT, kept) }
    }

    // ---- downloads

    /**
     * Meta's store sessions from Android's PackageInstaller (no bridge; QUERY_ALL_PACKAGES lets Q2I see other
     * installers' sessions). With [deep] and the bridge connected, the package dump is the fallback when the API
     * lists nothing.
     */
    suspend fun downloads(ctx: Context, deep: Boolean): Downloads {
        val app = ctx.applicationContext
        val api = runCatching {
            app.packageManager.packageInstaller.allSessions.map {
                InstallSession(it.sessionId, it.installerPackageName, it.appPackageName, it.progress)
            }
        }.onFailure { Log.i(TAG, "Install sessions unavailable: $it") }.getOrNull()
        var found = api?.let(InstallSessions::downloads)
        if (found.isNullOrEmpty() && deep && app.container.bridge.isConnected) {
            val r = runCatching { app.container.bridge.run(InstallSessions.DUMPSYS, 20_000) }.getOrNull()
            if (r != null && r.exitCode == 0) found = InstallSessions.downloads(InstallSessions.parse(r.stdout))
        }
        val list = found ?: return Downloads(null)
        val pm = app.packageManager
        val labels = list.mapNotNull { s ->
            s.appPackage?.let { p -> runCatching { pm.getApplicationLabel(pm.getApplicationInfo(p, 0)).toString() }.getOrNull() }
        }.distinct()
        val progress = list.mapNotNull { it.progress }.takeIf { it.isNotEmpty() }?.average()?.toFloat()
        return Downloads(list.size, labels, progress)
    }

    // ---- settings

    /** Saves the options and starts or stops the background guard to match. */
    fun setConfig(ctx: Context, change: (PowerGuardConfig) -> PowerGuardConfig): PowerGuardConfig {
        val s = store(ctx).update { it.copy(config = change(it.config).let { c -> c.copy(powerOffHours = SleepGuardPolicy.validHours(c.powerOffHours)) }) }
        if (s.config.powerOffHours == 0) cancelPowerOff(ctx)
        ensureService(ctx)
        return s.config
    }

    fun shouldRun(ctx: Context): Boolean = store(ctx).read().let { it.config.sleepGuardOn || it.config.autoKeepAwake || it.keepAwake != null }

    /** Starts [PowerGuardService] when an option needs it, or tells a running one to stop. Never throws. */
    fun ensureService(ctx: Context) {
        val app = ctx.applicationContext
        val run = runCatching { shouldRun(app) }.getOrDefault(false)
        if (run && !PowerGuardService.running) {
            runCatching { ContextCompat.startForegroundService(app, Intent(app, PowerGuardService::class.java)) }
                .onFailure { Log.w(TAG, "Couldn't start the sleep guard", it) }
        } else if (!run) {
            PowerGuardService.instance?.stopIfIdle()
        }
    }

    // ---- screen events (from PowerGuardService)

    fun onScreenOff(ctx: Context) {
        val app = ctx.applicationContext
        val sleepId = SystemClock.elapsedRealtime()
        prefs(app).edit { putLong(KEY_SLEEP_ID, sleepId) }
        val s = store(app).read()
        if (s.keepAwake != null) return
        scheduleAlarms(app, s.config, sleepId)
    }

    fun onScreenOn(ctx: Context) {
        val app = ctx.applicationContext
        prefs(app).edit { remove(KEY_SLEEP_ID) }
        cancelAlarms(app)
        if (store(app).read().sleep?.pending == true) SleepGuardJobService.enqueue(app, SleepGuardJobService.WAKE, 0)
    }

    private fun currentSleepId(ctx: Context): Long? = prefs(ctx).getLong(KEY_SLEEP_ID, -1).takeIf { it >= 0 }

    private fun pending(ctx: Context, action: String, sleepId: Long): PendingIntent = PendingIntent.getBroadcast(
        ctx, action.hashCode(),
        Intent(ctx, SleepGuardAlarmReceiver::class.java).setAction(action).putExtra(EXTRA_SLEEP_ID, sleepId),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Inexact alarms that may fire in doze (a few minutes late at most); they survive Q2I's process ending. */
    fun scheduleAlarms(ctx: Context, config: PowerGuardConfig, sleepId: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        if (config.wifiOff || config.bluetoothOff) {
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, sleepId + SleepGuardPolicy.SETTLE_MS, pending(ctx, ACTION_SETTLE, sleepId))
        }
        if (config.powerOffHours > 0) {
            val delayMs = SleepGuardPolicy.powerOffDelayMs(config.powerOffHours)
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, sleepId + delayMs, pending(ctx, ACTION_POWER_OFF, sleepId))
            prefs(ctx).edit { putLong(KEY_POWER_OFF_AT, System.currentTimeMillis() + delayMs) }
        }
    }

    fun cancelAlarms(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        am.cancel(pending(ctx, ACTION_SETTLE, 0))
        cancelPowerOff(ctx)
    }

    private fun cancelPowerOff(ctx: Context) {
        ctx.getSystemService(AlarmManager::class.java)?.cancel(pending(ctx, ACTION_POWER_OFF, 0))
        prefs(ctx).edit { remove(KEY_POWER_OFF_AT) }
    }

    /** Wall-clock time of a pending power off, for the footprint page and Settings. */
    fun powerOffAt(ctx: Context): Long? = prefs(ctx).getLong(KEY_POWER_OFF_AT, -1).takeIf { it > System.currentTimeMillis() }

    // ---- the alarm work (run in SleepGuardJobService, which holds a wake lock)

    suspend fun settle(ctx: Context, sleepId: Long) {
        val app = ctx.applicationContext
        if (interactive(app) || currentSleepId(app) != sleepId) return
        val s = store(app).read()
        if (!(s.config.wifiOff || s.config.bluetoothOff)) return
        val bridge = app.container.bridge
        if (!bridge.isConnected) bridge.connect()
        if (!bridge.isConnected) {
            log(app, "Sleep guard: no connection to the headset, so Wi-Fi and Bluetooth stayed on", false)
            return
        }
        val pc = runCatching { bridge.run(AdbClients.COMMAND, 10_000) }.getOrNull()
            ?.takeIf { it.exitCode == 0 && it.stdout.isNotBlank() }?.let { AdbClients.remote(it.stdout) > 0 }
        val ctxt = SleepContext(
            loopbackReady = bridge.loopbackOpen(),
            downloading = (downloads(app, deep = true).count ?: 0) > 0,
            pcConnected = pc,
            keepAwake = store(app).read().keepAwake != null,
            adbWifiOn = adbWifiOn(app),
        )
        if (interactive(app)) return
        sleepGuard(app).applySleep(sleepId, boot(app), ctxt)
        // Woke up while switching: put it back right away.
        if (interactive(app)) wake(app)
    }

    suspend fun powerOff(ctx: Context, sleepId: Long) {
        val app = ctx.applicationContext
        prefs(app).edit { remove(KEY_POWER_OFF_AT) }
        val s = store(app).read()
        val decision = SleepGuardPolicy.powerOff(
            s.config, sleepId, currentSleepId(app), interactive(app), plugged(app), s.keepAwake != null,
            (downloads(app, deep = false).count ?: 0) > 0,
        )
        if (decision is PowerOffDecision.Skip) {
            if (s.config.powerOffHours > 0 && !interactive(app)) log(app, "Sleep guard didn't power off: ${decision.reason}", true)
            return
        }
        val bridge = app.container.bridge
        if (!bridge.isConnected) bridge.connect()
        if (!bridge.isConnected) {
            log(app, "Sleep guard couldn't power off: no connection to the headset", false)
            return
        }
        // Wi-Fi and Bluetooth stay as they are across a restart: put them back before the headset goes down.
        val w = sleepGuard(app).wake("before powering off")
        if (interactive(app)) return
        log(app, "Sleep guard: powered off after ${s.config.powerOffHours} hours asleep", true)
        if (!w.ok) log(app, "Wi-Fi or Bluetooth may still be off after the headset starts again", false)
        val r = runCatching { bridge.run(PowerAction.POWER_OFF.command, 10_000) }.getOrNull()
        if (r != null && (r.exitCode > 0 || r.stdout.contains("Exception"))) log(app, "Power off was refused: ${r.message}", false)
    }

    /** Puts back Wi-Fi and Bluetooth; switches wireless debugging back on once Wi-Fi is connected. */
    suspend fun wake(ctx: Context) {
        val app = ctx.applicationContext
        val j = store(app).read().sleep ?: return
        if (!j.pending) return
        val bridge = app.container.bridge
        // With Wi-Fi off, the TLS route is gone: the loopback port is the way in (allowTcp).
        if (!bridge.isConnected) bridge.connect(allowTcp = true)
        val w = sleepGuard(app).wake()
        if (!w.ok) {
            notifyRadiosOff(app, w.message.ifBlank { "Q2I turned Wi-Fi or Bluetooth off while the headset slept and couldn't turn it back on." })
            return
        }
        cancelAlert(app)
        if (w.adbWifiWasOn && !adbWifiOn(app)) {
            withTimeoutOrNull(30_000) { while (!wifiConnected(app)) delay(1_000) }
            try {
                Settings.Global.putInt(app.contentResolver, ADB_WIFI_ENABLED, 1)
                WirelessKeeper.onQ2iEnabled(app)
                log(app, "Sleep guard: switched Q2I's wireless connection back on", true)
            } catch (e: SecurityException) {
                Log.i(TAG, "Couldn't switch wireless debugging back on: $e")
            }
        }
    }

    private fun wifiConnected(ctx: Context): Boolean = runCatching {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }.getOrDefault(false)

    /**
     * After a restart or when Q2I opens: ends a keep-awake no loop runs for (unless [PowerGuardService] can resume
     * it), and puts back Wi-Fi/Bluetooth left off by a sleep Q2I didn't see end.
     */
    suspend fun repair(ctx: Context) {
        val app = ctx.applicationContext
        val s = store(app).read()
        val ka = s.keepAwake
        if (ka != null && !PowerGuardService.keepAwakeRunning) {
            if (KeepAwakePolicy.mayResume(ka, Instant.now(), boot(app)) && PowerGuardService.running) {
                PowerGuardService.instance?.resumeKeepAwake()
            } else if (!KeepAwakePolicy.mayResume(ka, Instant.now(), boot(app))) {
                keepAwake(app).stop(KeepAwakeEnd.STALE)
            } else {
                ensureService(app)
            }
        }
        if (s.sleep?.pending == true && interactive(app)) wake(app)
        ensureService(app)
    }

    /** Undo everything: keep-awake off, radios back, battery saver back, options off. Returns what failed. */
    suspend fun restoreAll(ctx: Context): List<String> {
        val app = ctx.applicationContext
        val failed = mutableListOf<String>()
        PowerGuardService.instance?.cancelKeepAwakeLoop()
        if (!keepAwake(app).stop(KeepAwakeEnd.RESTORE)) failed += "keeping the headset awake"
        val w = sleepGuard(app).wake("Undo everything")
        if (!w.ok) failed += "Wi-Fi or Bluetooth"
        if (!powerSaving(app).undo("Undo everything").ok) failed += "battery saver"
        store(app).update { it.copy(config = PowerGuardConfig()) }
        cancelAlarms(app)
        ensureService(app)
        return failed
    }

    // ---- notifications, log, footprint

    private fun notifyRadiosOff(ctx: Context, text: String) {
        runCatching {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(NotificationChannel(ALERT_CHANNEL, "Sleep guard problems", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            nm.notify(
                ALERT_ID,
                Notification.Builder(ctx, ALERT_CHANNEL)
                    .setContentTitle("Wi-Fi or Bluetooth is still off")
                    .setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text))
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build(),
            )
        }.onFailure { Log.w(TAG, "Notification failed", it) }
    }

    private fun cancelAlert(ctx: Context) {
        runCatching { ctx.getSystemService(NotificationManager::class.java)?.cancel(ALERT_ID) }
    }

    fun log(ctx: Context, detail: String, ok: Boolean) {
        runCatching { ctx.container.store.log.append(LogEntry(Instant.now().toString(), LogKind.info, null, detail, LogBy.user, ok)) }
    }

    private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

    /** Lines for Settings > Q2I's own battery and memory use > running now. */
    fun footprintLines(ctx: Context): List<String> = buildList {
        val s = runCatching { store(ctx).read() }.getOrNull() ?: return@buildList
        if (PowerGuardService.keepAwakeRunning) add("Keep awake for downloads: one check a minute until downloads finish (3 hours at most)")
        if (PowerGuardService.running && (s.config.sleepGuardOn || s.config.autoKeepAwake)) {
            add("Sleep guard: waits for the screen to turn off or on; no checks in between")
        }
        powerOffAt(ctx)?.let {
            add("Power off at ${Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(clock)} if the headset stays asleep (one alarm)")
        }
    }
}
