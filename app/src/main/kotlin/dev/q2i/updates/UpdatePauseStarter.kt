package dev.q2i.updates

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.q2i.core.PauseServiceState
import dev.q2i.core.PauseStatus
import dev.q2i.core.UpdatePolicy
import java.time.Instant

/**
 * Starts the pause before unlock (LOCKED_BOOT_COMPLETED) and after Q2I itself was updated (its process was killed).
 * Runs in the `:vpn` process and never touches the app container (credential storage may still be locked).
 */
class UpdatePauseStarter : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        Thread({
            try {
                val store = UpdatePause.serviceStore(context)
                if (!UpdatePolicy.blocks(store.readConfig())) return@Thread
                UpdatePause.sync(context).onFailure {
                    val now = Instant.now().toString()
                    store.writeStatus(PauseStatus(PauseServiceState.ERROR, now, error = "Could not start after restart: ${it.message}", at = now))
                }
            } catch (e: Exception) {
                Log.e("Q2I", "Update pause start after ${intent.action} failed", e)
            } finally {
                pending.finish()
            }
        }, "q2i-update-pause-start").start()
    }
}
