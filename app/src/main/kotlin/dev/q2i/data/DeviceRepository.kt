package dev.q2i.data

import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Process
import android.os.storage.StorageManager
import dev.q2i.core.AppInfo
import dev.q2i.core.AppState
import dev.q2i.core.Applied
import dev.q2i.core.Catalog
import dev.q2i.core.DebloatEngine
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** Reads installed apps, usage and sizes from the Android APIs (no shell needed). */
class DeviceRepository(private val context: Context, private val clock: Clock) {
    private val pm = context.packageManager

    fun hasUsageAccess(): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java)
        return ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) ==
            AppOpsManager.MODE_ALLOWED
    }

    /**
     * Every user app plus every Meta package. Sleeping state comes from applied.json (only the
     * bridge can read standby buckets); disabled state is read directly.
     */
    fun loadApps(catalog: Catalog?, applied: Applied, running: Set<String>): List<AppInfo> {
        val flags = PackageManager.ApplicationInfoFlags.of(
            (PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS).toLong(),
        )
        val now = clock.instant()
        val usage = if (hasUsageAccess()) Usage.load(context, now) else Usage.EMPTY
        val storage = context.getSystemService(StorageStatsManager::class.java)
        return pm.getInstalledApplications(flags)
            .filter { appInfo ->
                val system = appInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0
                appInfo.packageName != context.packageName &&
                    (!system || catalog?.get(appInfo.packageName) != null || DebloatEngine.isMetaPackage(appInfo.packageName))
            }
            .map { appInfo ->
                val pkg = appInfo.packageName
                val sizes = runCatching {
                    storage.queryStatsForPackage(StorageManager.UUID_DEFAULT, pkg, Process.myUserHandle())
                }.getOrNull()
                val installedAt = runCatching {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.MATCH_DISABLED_COMPONENTS.toLong())).firstInstallTime
                }.getOrNull()
                AppInfo(
                    pkg = pkg,
                    label = catalog?.get(pkg)?.label ?: appInfo.loadLabel(pm).toString(),
                    isSystem = appInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0,
                    installedBytes = sizes?.appBytes ?: 0,
                    dataBytes = sizes?.dataBytes ?: 0,
                    lastUsed = usage.lastUsed[pkg],
                    installedAt = installedAt?.takeIf { it > 0 }?.let(Instant::ofEpochMilli),
                    foreground7d = usage.foreground7d[pkg] ?: Duration.ZERO,
                    foreground30d = usage.foreground30d[pkg] ?: Duration.ZERO,
                    backgroundRuns7d = usage.backgroundRuns7d[pkg] ?: 0,
                    runningNow = pkg in running,
                    state = when {
                        !appInfo.enabled -> AppState.DISABLED
                        pkg in applied.sleeping -> AppState.SLEEPING
                        else -> AppState.NORMAL
                    },
                    catalog = catalog?.get(pkg),
                )
            }
            .sortedBy { it.label.lowercase() }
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
}
