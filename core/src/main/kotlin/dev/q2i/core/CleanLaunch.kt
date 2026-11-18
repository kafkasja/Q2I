package dev.q2i.core

import kotlinx.coroutines.delay
import java.time.Clock

enum class StopReason { META_APP, YOUR_CHOICE }

data class StopItem(val pkg: String, val reason: StopReason)

data class CleanLaunchPlan(val stop: List<StopItem>, val closeIdle: Boolean) {
    val isEmpty: Boolean get() = stop.isEmpty() && !closeIdle
}

data class CleanLaunchResult(
    val stopped: List<String>,
    val failed: List<String>,
    val idleClosed: Boolean,
    val memBeforeBytes: Long?,
    val memAfterBytes: Long?,
) {
    /** Measured gain in free memory; null when either reading is missing. Can be negative (system noise). */
    val freedBytes: Long? get() = if (memBeforeBytes != null && memAfterBytes != null) memAfterBytes - memBeforeBytes else null
}

/** "Clean launch": closes what a game doesn't need right before it starts. Off by default. */
object CleanLaunch {
    /**
     * Never stopped, even when the catalog would allow it: audio spatializer, installs/updates, entitlement checks of
     * games, casting/recording, presence, the system bar host. Checked again in [CleanLaunchEngine.run].
     */
    val NEVER: Set<String> = setOf(
        "com.oculus.horizonmediaplayer", "com.oculus.ocms", "com.oculus.horizon", "oculus.platform",
        "com.oculus.metacam", "com.oculus.presence", "com.oculus.panelapp.library",
    )

    /** Catalog categories never stopped for a game (Link must keep running for PC VR; system is never touched). */
    private val keepCategories = setOf("system", "link", "assistant")

    private val stoppableRisks = setOf(Risk.SAFE, Risk.LOW, Risk.MEDIUM)

    fun mayStop(pkg: String, target: String): Boolean =
        Commands.isValidPackage(pkg) && pkg != target && pkg != "dev.q2i" && pkg !in NEVER && !Protection.isHardProtected(pkg)

    /**
     * [running] = `dumpsys activity lru` entries. Only packages that run now are planned, so the log and the result
     * say exactly what was closed. A YOUR_CHOICE entry must be a third-party app ([isUserApp], not a Meta package):
     * a Meta package can only be planned through the catalog rules.
     */
    fun plan(
        running: List<LruEntry>,
        target: String,
        settings: CleanLaunchSettings,
        catalog: Catalog?,
        isUserApp: (String) -> Boolean,
    ): CleanLaunchPlan {
        val pkgs = running.map { it.pkg }.distinct().filter { mayStop(it, target) }
        val stop = pkgs.mapNotNull { pkg ->
            val entry = catalog?.get(pkg)
            when {
                pkg in settings.alsoStop && !DebloatEngine.isMetaPackage(pkg) && isUserApp(pkg) -> StopItem(pkg, StopReason.YOUR_CHOICE)
                settings.stopMetaApps && entry != null && !Protection.isProtected(pkg, entry) &&
                    entry.risk in stoppableRisks && entry.category !in keepCategories &&
                    entry.allowed.isNotEmpty() -> StopItem(pkg, StopReason.META_APP)
                else -> null
            }
        }.sortedBy { it.pkg }
        return CleanLaunchPlan(stop, settings.closeIdleApps)
    }
}

/**
 * Runs a [CleanLaunchPlan] through the bridge and measures free memory before and after. [memAvailable] is
 * ActivityManager.MemoryInfo.availMem (app side); [settleMs] lets the kernel reclaim before the second reading.
 */
class CleanLaunchEngine(private val shell: Shell, private val store: StateStore, private val clock: Clock) {
    suspend fun run(plan: CleanLaunchPlan, target: String, memAvailable: () -> Long?, settleMs: Long = 1_000): CleanLaunchResult {
        val before = memAvailable()
        val stopped = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (item in plan.stop) {
            // Re-checked here: a plan built from stale data never reaches a protected package.
            if (!CleanLaunch.mayStop(item.pkg, target)) {
                failed += item.pkg
                continue
            }
            val r = runCatching { shell.run(Commands.forceStop(item.pkg)) }.onFailure(::rethrowCancellation).getOrNull()
            if (r?.ok == true) stopped += item.pkg else failed += item.pkg
        }
        val idle = plan.closeIdle &&
            runCatching { shell.run(Commands.KILL_ALL) }.onFailure(::rethrowCancellation).getOrNull()?.ok == true
        if ((stopped.isNotEmpty() || idle) && settleMs > 0) delay(settleMs)
        val after = memAvailable()
        val result = CleanLaunchResult(stopped, failed, idle, before, after)
        store.log.append(LogEntry(clock.instant().toString(), LogKind.info, target, describe(result), LogBy.user, failed.isEmpty()))
        return result
    }

    companion object {
        fun describe(r: CleanLaunchResult): String = buildString {
            append("Clean launch: closed ${r.stopped.size} app${if (r.stopped.size == 1) "" else "s"}")
            if (r.idleClosed) append(" and idle background apps")
            if (r.memBeforeBytes != null && r.memAfterBytes != null) {
                append("; free memory ${formatBytes(r.memBeforeBytes)} → ${formatBytes(r.memAfterBytes)}")
            }
            if (r.failed.isNotEmpty()) append("; couldn't close ${r.failed.joinToString()}")
        }
    }
}
