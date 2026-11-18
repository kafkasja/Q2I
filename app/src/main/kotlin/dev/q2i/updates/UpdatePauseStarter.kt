package dev.q2i.updates

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import dev.q2i.core.PauseServiceState
import dev.q2i.core.PauseStatus
import java.time.Instant

/**
 * Starts the pause before unlock (LOCKED_BOOT_COMPLETED) and after Q2I itself was updated (its process was killed).
 * Runs in the `:vpn` process and never touches the app container (credential storage may still be locked). When
 * nothing needs pausing, the process ends itself right after the check.

 */
class UpdatePauseStarter : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            UpdatePause.exitWhenIdle()
            return
        }
        val pending = goAsync()
        Thread({
            try {
                val store = UpdatePause.serviceStore(context)
                // An Update now window that ended while the headset was off counts as paused: the pause must be back
                // before Meta's updater checks, a few seconds after the restart (the main process records it later).
                if (!PauseRules.shouldBlock(store.readConfig(), Instant.now(), Build.FINGERPRINT)) return@Thread
                UpdatePause.sync(context).onFailure {
                    val now = Instant.now().toString()
                    store.writeStatus(PauseStatus(PauseServiceState.ERROR, now, error = "Could not start after restart: ${it.message}", at = now))
                }
            } catch (e: Exception) {
                Log.e("Q2I", "Update pause start after ${intent.action} failed", e)
            } finally {
                pending.finish()
                // Nothing to pause (the usual case): this process was started only to look. End it rather than
                // leaving a cached :vpn process behind after every restart and every Q2I update.
                UpdatePause.exitWhenIdle()
            }
        }, "q2i-update-pause-start").start()
    }
}
