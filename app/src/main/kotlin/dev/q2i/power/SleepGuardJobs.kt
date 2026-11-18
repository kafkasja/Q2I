package dev.q2i.power

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The sleep guard's alarms (settle, power off): hands the work to [SleepGuardJobService], which holds a wake lock. */
class SleepGuardAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val sleepId = intent.getLongExtra(PowerGuards.EXTRA_SLEEP_ID, -1)
        when (intent.action) {
            PowerGuards.ACTION_SETTLE -> SleepGuardJobService.enqueue(context, SleepGuardJobService.SETTLE, sleepId)
            PowerGuards.ACTION_POWER_OFF -> SleepGuardJobService.enqueue(context, SleepGuardJobService.POWER_OFF, sleepId)
        }
    }
}

/**
 * One-off work for the sleep guard and repairs: switch radios off after the settle time, power off, put radios back
 * on wake, and the checks after a restart or an app update. Expedited, so it runs at once even while the headset
 * dozes; falls back to a normal job when the expedited quota is used up.
 */
class SleepGuardJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters): Boolean {
        val what = params.extras.getString(EXTRA_WHAT)
        val sleepId = params.extras.getLong(PowerGuards.EXTRA_SLEEP_ID, -1)
        scope.launch {
            try {
                withTimeoutOrNull(BUDGET_MS) {
                    when (what) {
                        SETTLE -> PowerGuards.settle(applicationContext, sleepId)
                        POWER_OFF -> PowerGuards.powerOff(applicationContext, sleepId)
                        WAKE -> PowerGuards.wake(applicationContext)
                        REPAIR -> PowerGuards.repair(applicationContext)
                        STOP_RETRY -> PowerGuards.retryStop(applicationContext, params.extras.getInt(EXTRA_ATTEMPT, 1))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(PowerGuards.TAG, "Sleep guard job $what failed", e)
                PowerGuards.log(applicationContext, "Sleep guard step failed: ${e.message ?: e::class.simpleName}", false)
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val SETTLE = "settle"
        const val POWER_OFF = "powerOff"
        const val WAKE = "wake"
        const val REPAIR = "repair"
        /** Another try at letting the headset sleep again after keep-awake ([dev.q2i.core.KeepAwakeRetry]). */
        const val STOP_RETRY = "stopRetry"
        private const val EXTRA_WHAT = "what"
        private const val EXTRA_ATTEMPT = "attempt"
        private const val BUDGET_MS = 3 * 60_000L
        private val IDS = mapOf(SETTLE to 4230, POWER_OFF to 4231, WAKE to 4232, REPAIR to 4233, STOP_RETRY to 4234)
        val JOB_IDS: Collection<Int> get() = IDS.values

        /** A one-off job after [delayMs] (not expedited: those can't wait). */
        fun enqueueLater(context: Context, what: String, delayMs: Long, attempt: Int) {
            val js = context.getSystemService(JobScheduler::class.java) ?: return
            val extras = PersistableBundle().apply {
                putString(EXTRA_WHAT, what)
                putInt(EXTRA_ATTEMPT, attempt)
            }
            val job = JobInfo.Builder(IDS.getValue(what), ComponentName(context, SleepGuardJobService::class.java))
                .setMinimumLatency(delayMs)
                .setOverrideDeadline(delayMs + 60_000L)
                .setExtras(extras)
                .build()
            val ok = runCatching { js.schedule(job) == JobScheduler.RESULT_SUCCESS }.getOrDefault(false)
            if (!ok) Log.w(PowerGuards.TAG, "Could not schedule sleep guard job $what")
        }

        fun enqueue(context: Context, what: String, sleepId: Long) {
            val js = context.getSystemService(JobScheduler::class.java) ?: return
            val extras = PersistableBundle().apply {
                putString(EXTRA_WHAT, what)
                putLong(PowerGuards.EXTRA_SLEEP_ID, sleepId)
            }
            val component = ComponentName(context, SleepGuardJobService::class.java)
            val id = IDS.getValue(what)
            val expedited = runCatching {
                js.schedule(JobInfo.Builder(id, component).setExpedited(true).setExtras(extras).build()) == JobScheduler.RESULT_SUCCESS
            }.getOrDefault(false)
            if (expedited) return
            val ok = runCatching {
                js.schedule(JobInfo.Builder(id, component).setOverrideDeadline(0).setExtras(extras).build()) == JobScheduler.RESULT_SUCCESS
            }.getOrDefault(false)
            if (!ok) Log.w(PowerGuards.TAG, "Could not schedule sleep guard job $what")
        }
    }
}

/** After a restart or an update of Q2I: repair leftovers (keep-awake, radios) and start the guard if it is on. */
class PowerGuardStarter : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // Alarms don't survive a restart; forget the shown power-off time with them.
                if (intent.action == Intent.ACTION_BOOT_COMPLETED) PowerGuards.cancelAlarms(context)
                // Both are allowed to start a foreground service from the background.
                PowerGuards.ensureService(context)
                SleepGuardJobService.enqueue(context, SleepGuardJobService.REPAIR, -1)
            }
        }
    }
}
