package dev.q2i.data

import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Process
import android.os.SystemClock
import android.os.storage.StorageManager
import android.util.Log
import dev.q2i.core.AppInfo
import dev.q2i.core.AppState
import dev.q2i.core.Applied
import dev.q2i.core.Catalog
import dev.q2i.core.DebloatEngine
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Reads installed apps, usage and sizes from the Android APIs (no shell needed).
 *
 * The package list and enabled flags are read on every call (one binder call). Labels and sizes
 * are cached per (package, lastUpdateTime) and usage stats for [SLOW_MS]: they cost one APK open
 * and one binder call per app, so they are only re-read by a "slow" load (see [loadApps]).
 */
class DeviceRepository(private val context: Context, private val clock: Clock) {
    private val pm = context.packageManager

    private data class Cached(val updatedAt: Long, val label: String, val appBytes: Long, val dataBytes: Long)

    private val cache = HashMap<String, Cached>()
    private var usage: Usage? = null
    private var usageAt = 0L
    @Volatile private var stale = true

    /** Forget the slow data (a package was installed, updated or removed): the next load re-reads it. */
    fun invalidate() {
        stale = true
    }

    /** True when the next [loadApps] without `slow` would still re-read the slow data. */
    val slowDue: Boolean get() = stale || usage == null || SystemClock.elapsedRealtime() - usageAt > SLOW_MS

    fun hasUsageAccess(): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java)
        return ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) ==
            AppOpsManager.MODE_ALLOWED
    }

    /**
     * Every user app plus every Meta package. Sleeping state comes from applied.json (only the
     * bridge can read standby buckets); disabled state is read directly. With [slow] (or when the
     * cache is older than [SLOW_MS] or was invalidated) usage, sizes and new labels are re-read.
     */
    @Synchronized
    fun loadApps(catalog: Catalog?, applied: Applied, running: Set<String>, slow: Boolean = false): List<AppInfo> {
        val t0 = SystemClock.elapsedRealtime()
        val readSlow = slow || slowDue
        // Cleared before reading, so a package change during this load still makes the next one slow.
        if (readSlow) stale = false
        val flags = PackageManager.PackageInfoFlags.of(
            (PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS).toLong(),
        )
        val packages = pm.getInstalledPackages(flags).filter { p ->
            val a = p.applicationInfo ?: return@filter false
            val system = a.flags and ApplicationInfo.FLAG_SYSTEM != 0
            p.packageName != context.packageName &&
                (!system || catalog?.get(p.packageName) != null || DebloatEngine.isMetaPackage(p.packageName))
        }
        val t1 = SystemClock.elapsedRealtime()
        if (readSlow) {
            usage = if (!hasUsageAccess()) Usage.EMPTY else runCatching { Usage.load(context, clock.instant()) }
                .onFailure { Log.w(PERF, "Could not read usage stats", it) }
                .getOrNull() ?: Usage.EMPTY
            usageAt = SystemClock.elapsedRealtime()
        }
        val t2 = SystemClock.elapsedRealtime()
        val u = usage ?: Usage.EMPTY
        val storage = context.getSystemService(StorageStatsManager::class.java)
        val installed = HashSet<String>(packages.size * 2)
        var fresh = 0
        val apps = packages.mapNotNull { p ->
            val a = p.applicationInfo ?: return@mapNotNull null
            val pkg = p.packageName
            installed += pkg
            val known = cache[pkg]
            val c = if (known != null && known.updatedAt == p.lastUpdateTime && !readSlow) {
                known
            } else {
                fresh++
                // Labels change only with an update; sizes are re-read on every slow load.
                val label = known?.takeIf { it.updatedAt == p.lastUpdateTime }?.label
                    ?: catalog?.get(pkg)?.label ?: a.loadLabel(pm).toString()
                val sizes = runCatching { storage.queryStatsForPackage(StorageManager.UUID_DEFAULT, pkg, Process.myUserHandle()) }.getOrNull()
                Cached(p.lastUpdateTime, label, sizes?.appBytes ?: 0, sizes?.dataBytes ?: 0).also { cache[pkg] = it }
            }
            toAppInfo(p, a, c, u, catalog, applied, running)
        }.sortedBy { it.label.lowercase() }
        cache.keys.retainAll(installed)
        Log.d(
            PERF, "loadApps ${if (readSlow) "slow" else "fast"}: ${apps.size} apps, list ${t1 - t0} ms, " +
                "usage ${t2 - t1} ms, labels+sizes ($fresh read) ${SystemClock.elapsedRealtime() - t2} ms",
        )
        return apps
    }

    private fun toAppInfo(
        p: PackageInfo, a: ApplicationInfo, c: Cached, u: Usage, catalog: Catalog?, applied: Applied, running: Set<String>,
    ): AppInfo {
        val pkg = p.packageName
        return AppInfo(
            pkg = pkg,
            label = c.label,
            isSystem = a.flags and ApplicationInfo.FLAG_SYSTEM != 0,
            installedBytes = c.appBytes,
            dataBytes = c.dataBytes,
            lastUsed = u.lastUsed[pkg],
            installedAt = p.firstInstallTime.takeIf { it > 0 }?.let(Instant::ofEpochMilli),
            foreground7d = u.foreground7d[pkg] ?: Duration.ZERO,
            foreground30d = u.foreground30d[pkg] ?: Duration.ZERO,
            backgroundRuns7d = u.backgroundRuns7d[pkg] ?: 0,
            runningNow = pkg in running,
            state = when {
                !a.enabled -> AppState.DISABLED
                pkg in applied.sleeping -> AppState.SLEEPING
                else -> AppState.NORMAL
            },
            catalog = catalog?.get(pkg),
        )
    }

    private class Usage(
        val lastUsed: Map<String, Instant>,
        val foreground7d: Map<String, Duration>,
        val foreground30d: Map<String, Duration>,
        val backgroundRuns7d: Map<String, Int>,
    ) {
        companion object {
            val EMPTY = Usage(emptyMap(), emptyMap(), emptyMap(), emptyMap())

            fun load(context: Context, now: Instant): Usage {
                val usm = context.getSystemService(UsageStatsManager::class.java)
                val end = now.toEpochMilli()
                val week = now.minus(Duration.ofDays(7)).toEpochMilli()
                val month = now.minus(Duration.ofDays(30)).toEpochMilli()
                // A long window so "last used" covers apps idle for months.
                val year = now.minus(Duration.ofDays(365)).toEpochMilli()
                val all = usm.queryAndAggregateUsageStats(year, end)
                val m30 = usm.queryAndAggregateUsageStats(month, end)
                val m7 = usm.queryAndAggregateUsageStats(week, end)
                val bg = mutableMapOf<String, Int>()
                val events = usm.queryEvents(week, end)
                val e = UsageEvents.Event()
                while (events.hasNextEvent()) {
                    events.getNextEvent(e)
                    if (e.eventType == UsageEvents.Event.FOREGROUND_SERVICE_START) bg.merge(e.packageName, 1, Int::plus)
                }
                return Usage(
                    lastUsed = all.mapValues { it.value.lastTimeVisible }.filterValues { it > 0 }.mapValues { Instant.ofEpochMilli(it.value) },
                    foreground7d = m7.mapValues { Duration.ofMillis(it.value.totalTimeInForeground) },
                    foreground30d = m30.mapValues { Duration.ofMillis(it.value.totalTimeInForeground) },
                    backgroundRuns7d = bg,
                )
            }
        }
    }

    companion object {
        const val PERF = "Q2I.Perf"

        /** Usage stats and sizes are re-read at most this often unless a package changed. */
        const val SLOW_MS = 5 * 60_000L
    }
}
