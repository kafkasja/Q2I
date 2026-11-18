package dev.q2i.power

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import dev.q2i.R
import dev.q2i.container
import dev.q2i.core.KeepAwakeBy
import dev.q2i.core.KeepAwakeEnd
import dev.q2i.core.KeepAwakePolicy
import dev.q2i.core.KeepAwakeStep
import dev.q2i.footprint.WirelessKeeper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

/**
 * Runs only while the sleep guard or automatic keep-awake is switched on, or while Q2I keeps the headset awake for
 * downloads. Event-driven: it listens for the screen turning off and on (these broadcasts only reach a running
 * app) and does nothing in between. The keep-awake loop checks downloads once a minute, only while it runs.
 */
class PowerGuardService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var keepJob: Job? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> scope.launch { guard { onScreenOff() } }
                Intent.ACTION_SCREEN_ON -> scope.launch { guard { PowerGuards.onScreenOn(applicationContext) } }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        running = true
        ContextCompat.registerReceiver(
            this, screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!startInForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_KEEP_AWAKE -> startKeepAwake(KeepAwakeBy.USER)
            ACTION_STOP_KEEP_AWAKE -> stopKeepAwake(KeepAwakeEnd.CANCELLED)
            else -> scope.launch { guard { PowerGuards.repair(applicationContext) } }
        }
        stopIfIdle()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        keepAwakeRunning = false
        if (instance === this) instance = null
        runCatching { unregisterReceiver(screenReceiver) }
        scope.cancel()
        super.onDestroy()
    }

    /** Stops when nothing needs it any more. */
    fun stopIfIdle() {
        if (keepJob?.isActive == true) return
        if (!PowerGuards.shouldRun(applicationContext)) stopSelf()
    }

    private suspend fun onScreenOff() {
        val app = applicationContext
        val s = PowerGuards.store(app).read()
        if (s.keepAwake == null && s.config.autoKeepAwake && (PowerGuards.downloads(app, deep = true).count ?: 0) > 0) {
            startKeepAwake(KeepAwakeBy.AUTO)
            return
        }
        PowerGuards.onScreenOff(app)
    }

    fun resumeKeepAwake() = startKeepAwake(null)

    /** [by] null: resume the journalled keep-awake after a service restart. */
    fun startKeepAwake(by: String?) {
        if (keepJob?.isActive == true) return
        keepAwakeRunning = true
        keepJob = scope.launch { keepAwakeLoop(by) }
        refreshNotification()
    }

    fun stopKeepAwake(reason: KeepAwakeEnd) {
        val job = keepJob
        scope.launch {
            job?.cancel()
            job?.join()
            guard { PowerGuards.stopKeepAwake(applicationContext, reason) }
            afterKeepAwake()
        }
    }

    /** Undo everything: stops the loop; the caller sends the undo itself. */
    fun cancelKeepAwakeLoop() {
        keepJob?.cancel()
        keepAwakeRunning = false
        refreshNotification()
    }

    private suspend fun keepAwakeLoop(by: String?) {
        val app = applicationContext
        val lease = WirelessKeeper.hold(app, KEEP_AWAKE_HOLD)
        try {
            val ka = PowerGuards.keepAwake(app)
            if (by != null) {
                app.container.bridge.connect()
                if (!PowerGuards.startKeepAwake(app, by)) return
            } else if (ka.active == null) {
                return
            }
            var quiet = 0
            while (true) {
                delay(KeepAwakePolicy.POLL_MS)
                val j = ka.active ?: return
                val d = PowerGuards.downloads(app, deep = true).count
                when (val step = KeepAwakePolicy.step(j, Instant.now(), d, quiet)) {
                    is KeepAwakeStep.Continue -> quiet = step.quiet
                    is KeepAwakeStep.End -> {
                        withContext(NonCancellable) { PowerGuards.stopKeepAwake(app, step.reason) }
                        return
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(PowerGuards.TAG, "Keep awake failed", e)
            withContext(NonCancellable) { runCatching { PowerGuards.stopKeepAwake(app, KeepAwakeEnd.CANCELLED) } }
        } finally {
            lease.release()
            if (keepJob === currentCoroutineContext()[Job]) keepJob = null
            withContext(NonCancellable) { afterKeepAwake() }
        }
    }

    private fun afterKeepAwake() {
        keepAwakeRunning = keepJob?.isActive == true
        if (!keepAwakeRunning) {
            // The headset may now go to sleep without a new screen-off broadcast: arm the sleep guard for it.
            if (!PowerGuards.interactive(applicationContext)) PowerGuards.onScreenOff(applicationContext)
        }
        refreshNotification()
        stopIfIdle()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Sleep and downloads", NotificationManager.IMPORTANCE_MIN))
        val b = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_launcher_foreground).setOngoing(true)
        if (keepAwakeRunning) {
            val stop = PendingIntent.getForegroundService(
                this, 1, Intent(this, PowerGuardService::class.java).setAction(ACTION_STOP_KEEP_AWAKE), PendingIntent.FLAG_IMMUTABLE,
            )
            b.setContentTitle("Keeping the headset awake for downloads")
                .setContentText("The screen stays on and uses battery. Plug in if you can.")
                .addAction(Notification.Action.Builder(null, "Stop", stop).build())
        } else {
            b.setContentTitle("Sleep guard").setContentText("Q2I acts only when the headset goes to sleep or wakes up.")
        }
        return b.build()
    }

    private fun startInForeground(): Boolean = runCatching {
        startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }.onFailure { Log.w(PowerGuards.TAG, "Sleep guard couldn't start", it) }.isSuccess

    private fun refreshNotification() {
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification()) }
    }

    private suspend fun guard(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(PowerGuards.TAG, "Sleep guard step failed", e)
        }
    }

    companion object {
        private const val CHANNEL = "power_guard"
        private const val NOTIFICATION_ID = 30
        const val ACTION_KEEP_AWAKE = "dev.q2i.power.KEEP_AWAKE"
        const val ACTION_STOP_KEEP_AWAKE = "dev.q2i.power.STOP_KEEP_AWAKE"
        const val KEEP_AWAKE_HOLD = "Keep awake for downloads"

        @Volatile var running = false
            private set

        @Volatile var keepAwakeRunning = false
            private set

        @Volatile var instance: PowerGuardService? = null
            private set

        /** From a visible Q2I screen (allowed to start a foreground service). */
        fun keepAwake(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, PowerGuardService::class.java).setAction(ACTION_KEEP_AWAKE))
        }

        fun stopKeepAwake(ctx: Context) {
            val s = instance
            if (s != null) s.stopKeepAwake(KeepAwakeEnd.CANCELLED)
            else ContextCompat.startForegroundService(ctx, Intent(ctx, PowerGuardService::class.java).setAction(ACTION_STOP_KEEP_AWAKE))
        }
    }
}
