package dev.q2i.updates

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.Log
import dev.q2i.container
import dev.q2i.core.LogBy
import dev.q2i.core.LogKind
import dev.q2i.core.UpdateCommands
import dev.q2i.core.UpdateEvent
import dev.q2i.core.UpdatePlanner
import dev.q2i.core.UpdatePolicy
import dev.q2i.core.UpdatesConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant

/** Pure rules for the pause process, which reads updates.json but never writes it. */
object PauseRules {
    /**
     * Whether the pause should run at [now]: PAUSED, or an Update now window that is over (or a new build is
     * installed). The main process writes that change to updates.json later (it may still be locked after a restart);
     * the pause doesn't wait for it, so it is back before Meta's updater checks after a restart.
     */
    fun shouldBlock(c: UpdatesConfig, now: Instant, build: String): Boolean =
        UpdatePolicy.blocks(UpdatePolicy.settle(c, now, build).first)

    /** How long to wait before the window-end check for a window ending at [endsAt] (a little after the end). */
    fun delayUntil(endsAt: Instant, now: Instant): Long =
        (Duration.between(now, endsAt).toMillis() + GRACE_MS).coerceAtLeast(0)

    const val GRACE_MS = 60_000L
}

/**
 * Main process: ends an Update now window that is over (new build, or 24 h passed) and starts the pause again.
 * Called at boot, from the 15-minute job and from the one-off job at the end of the window.
 */
object UpdateCheck {
    const val WINDOW_JOB_ID = 4202

    suspend fun settle(context: Context, by: LogBy): UpdateEvent? {
        val c = context.container
        val event = try {
            c.updates.settle(Build.FINGERPRINT, by)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            c.engine.log(LogKind.error, UpdateCommands.UPDATER, "Update pause check failed: ${e.message}", by, false)
            null
        }
        // "Update when Q2I supports it": a Q2I update may have brought a catalog for a newer Horizon OS version.
        val target = UpdatePlanner.supportedTarget(
            c.catalogs.filter { it.file.device.isEmpty() || it.file.device == Build.DEVICE }.mapNotNull { it.file.vrosBuild },
            c.vrosBuild,
        )
        val opened = c.updates.followPlan(Build.FINGERPRINT, c.vrosBuild, target, by)
        if (event != null || opened) {
            UpdatePause.sync(context).onFailure {
                c.engine.log(LogKind.error, UpdateCommands.UPDATER, "Could not change the system update pause: ${it.message}", by, false)
            }
        }
        return event
    }

    /**
     * One check shortly after an Update now window ends, so the pause returns without a restart or Q2I being opened
     * (the 15-minute battery job checks too). Persisted across restarts; replaces an earlier one.
     */
    fun scheduleWindowEnd(context: Context, endsAt: Instant) {
        val js = context.getSystemService(JobScheduler::class.java) ?: return
        val job = JobInfo.Builder(WINDOW_JOB_ID, ComponentName(context, UpdateCheckJobService::class.java))
            .setMinimumLatency(PauseRules.delayUntil(endsAt, Instant.now()))
            .setPersisted(true)
            .build()
        if (js.schedule(job) != JobScheduler.RESULT_SUCCESS) Log.w("Q2I", "Could not schedule the Update now window check")
    }
}

/** The one-off check at the end of an Update now window. */
class UpdateCheckJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters): Boolean {
        scope.launch {
            try {
                UpdateCheck.settle(applicationContext, LogBy.drift)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("Q2I", "Update now window check failed", e)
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
}
