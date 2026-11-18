package dev.q2i.shell

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.q2i.container
import dev.q2i.core.ShellStartReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Shell mode's on/off component (disabled in the manifest; enabled only while Shell mode is on, so the PC restore
 * script can switch Shell mode off with one `pm disable`). After a restart it opens Q2I and starts the watcher; after
 * an update of Q2I it only starts the watcher again. [dev.q2i.BootReceiver]'s work runs in parallel, unchanged.
 */
class ShellStarterReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                if (!ShellStarter.checkGuard(context).enabled) return@launch
                if (!context.container.libraryRepo.hasUsageAccess()) {
                    Log.w("Q2I", "Shell mode: no usage access; the watcher can't run")
                } else {
                    ShellWatchService.start(context)
                }
                if (action == Intent.ACTION_BOOT_COMPLETED) ShellStarter.open(context, ShellStartReason.BOOT)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("Q2I", "Shell mode: start after restart failed", e)
            } finally {
                pending.finish()
            }
        }
    }
}
