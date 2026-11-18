package dev.q2i.data

import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.FeatureInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Process
import android.os.SystemClock
import android.os.storage.StorageManager
import android.util.Log
import dev.q2i.core.AppKind
import dev.q2i.core.AppClassifier
import dev.q2i.core.Catalog
import dev.q2i.core.Commands
import dev.q2i.core.DebloatEngine
import dev.q2i.core.LibraryApp
import dev.q2i.core.LibraryCacheEntry
import dev.q2i.core.LibraryCacheStore
import dev.q2i.core.LibraryVisibility
import dev.q2i.core.Protection
import dev.q2i.container
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * The launchable apps for the Library, read from PackageManager (no shell needed).
 *
 * Fast part on every load: four binder calls (three activity queries and the package list). Label, kind and source
 * are cached per (package, lastUpdateTime), in memory and in library-cache.json so a cold start skips reading them;
 * usage and sizes are re-read at most every [DeviceRepository.SLOW_MS] unless a package changed.
 *
 * Setup flows, environments and system panels are left out ([LibraryVisibility], using [catalog]).
 */
class LibraryRepository(
    private val context: Context,
    private val clock: Clock,
    private val catalog: () -> Catalog? = { context.container.catalog },
    private val diskCache: LibraryCacheStore = LibraryCacheStore(File(context.cacheDir, "library")),
) {
    private val pm = context.packageManager

    private val cache = HashMap<String, LibraryCacheEntry>()
    /** The key the in-memory cache was read from disk with; null until the first load. */
    private var diskKey: String? = null
    private var lastUsed: Map<String, Instant> = emptyMap()
    private var sizes: Map<String, Long> = emptyMap()
    private var slowAt = 0L
    @Volatile private var stale = true

    /** A package was installed, updated or removed: the next load re-reads the slow data. */
    fun invalidate() {
        stale = true
    }

    /** True when usage and sizes should be read again (never read, older than 5 minutes, or a package changed). */
    val slowDue: Boolean get() = stale || slowAt == 0L || SystemClock.elapsedRealtime() - slowAt > DeviceRepository.SLOW_MS

    fun hasUsageAccess(): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java)
        return ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) ==
            AppOpsManager.MODE_ALLOWED
    }

    /**
     * Explicit launch intent for [pkg], or null. Order: getLaunchIntentForPackage (MAIN + INFO, then LAUNCHER), then
     * MAIN + the Oculus VR category. Never an implicit INFO intent: with several matches it opens the VR resolver.
     */
    fun launchIntent(pkg: String): Intent? {
        if (!Commands.isValidPackage(pkg)) return null
        pm.getLaunchIntentForPackage(pkg)?.let { return it }
        val vr = Intent(Intent.ACTION_MAIN).addCategory(AppClassifier.CATEGORY_VR).setPackage(pkg)
        val ri = pm.queryIntentActivities(vr, PackageManager.ResolveInfoFlags.of(0)).firstOrNull { it.activityInfo.exported } ?: return null
        return Intent(Intent.ACTION_MAIN).addCategory(AppClassifier.CATEGORY_VR)
            .setClassName(pkg, ri.activityInfo.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** The name users know for [pkg] (cached when the Library has loaded it). */
    fun label(pkg: String): String = synchronized(this) { cache[pkg]?.label } ?: runCatching {
        pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0)).loadLabel(pm).toString()
    }.getOrDefault(pkg)

    /** VR or 2D for a Library app: from the cache, or after one load. Null when [pkg] isn't in the Library. Not on main. */
    fun kindOf(pkg: String): AppKind? =
        synchronized(this) { cache[pkg]?.kind } ?: load().firstOrNull { it.pkg == pkg }?.kind

    @Synchronized
    fun load(slow: Boolean = false): List<LibraryApp> {
        val t0 = SystemClock.elapsedRealtime()
        val readSlow = slow
        if (readSlow) stale = false
        val hits = launchHits()
        val tq = SystemClock.elapsedRealtime()
        val installed = pm.getInstalledPackages(
            PackageManager.PackageInfoFlags.of((PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS).toLong()),
        ).associateBy { it.packageName }
        val t1 = SystemClock.elapsedRealtime()
        if (readSlow) readSlow(hits.keys)
        val t2 = SystemClock.elapsedRealtime()
        val fromDisk = loadDiskCache(installed[context.packageName]?.lastUpdateTime ?: 0L)
        val t3 = SystemClock.elapsedRealtime()
        val catalog = catalog()
        var fresh = 0
        var left = 0
        val apps = hits.mapNotNull { (pkg, hit) ->
            val info = installed[pkg] ?: return@mapNotNull null
            val a = info.applicationInfo ?: hit.ri.activityInfo.applicationInfo
            val system = a.flags and ApplicationInfo.FLAG_SYSTEM != 0
            if (system && (hit.category == AppClassifier.CATEGORY_VR || Protection.isHardProtected(pkg))) return@mapNotNull null
            if (!LibraryVisibility.listed(pkg, catalog?.get(pkg), system || DebloatEngine.isMetaPackage(pkg))) {
                left++
                return@mapNotNull null
            }
            val known = cache[pkg]
            val s = if (known != null && known.updatedAt == info.lastUpdateTime) known else {
                fresh++
                readStatic(pkg, a, hit, system, info.lastUpdateTime).also { cache[pkg] = it }
            }
            LibraryApp(
                pkg = pkg,
                label = s.label,
                kind = s.kind,
                source = s.source,
                enabled = a.enabled,
                installedAt = info.firstInstallTime.takeIf { it > 0 }?.let(Instant::ofEpochMilli),
                updatedAtMs = info.lastUpdateTime,
                lastUsed = lastUsed[pkg],
                sizeBytes = sizes[pkg],
            )
        }
        val listed = apps.mapTo(HashSet()) { it.pkg }
        val dropped = cache.keys.retainAll(listed)
        val t4 = SystemClock.elapsedRealtime()
        if (fresh > 0 || dropped) saveDiskCache()
        val t5 = SystemClock.elapsedRealtime()
        Log.d(
            DeviceRepository.PERF, "library ${if (readSlow) "slow" else "fast"}: ${apps.size} apps ($left left out), total ${t5 - t0} ms: " +
                "query ${tq - t0}+${t1 - tq} ms, usage+sizes ${t2 - t1} ms, cache read ${t3 - t2} ms ($fromDisk from disk), " +
                "labels+kinds ($fresh read) ${t4 - t3} ms, cache write ${t5 - t4} ms",
        )
        // Debug builds: which turned-off (pm disable-user) packages the activity queries still return.
        if (readSlow && isDebuggable()) {
            Log.d(DeviceRepository.PERF, "library: turned off and listed: ${apps.filter { !it.enabled }.joinToString { it.pkg }}")
            Log.v(DeviceRepository.PERF, "library: ${apps.joinToString { "${it.pkg}=${it.kind}/${it.source}" }}")
        }
        return apps
    }

    /**
     * Fills the in-memory cache from disk once per process. The key covers what labels and kinds depend on besides
     * the package itself: Q2I's own build ([selfUpdatedAt], so a new classifier never reads old results) and the
     * locale. Returns how many entries came from disk.
     */
    private fun loadDiskCache(selfUpdatedAt: Long): Int {
        val key = "$selfUpdatedAt/${context.resources.configuration.locales.toLanguageTags()}"
        if (diskKey == key) return 0
        // Q2I updated in place or the locale changed: what is in memory was read under the old key.
        if (diskKey != null) cache.clear()
        diskKey = key
        val read = runCatching { diskCache.read(key) }
            .onFailure { Log.w(DeviceRepository.PERF, "Could not read the Library cache", it) }.getOrDefault(emptyMap())
        read.forEach { (pkg, e) -> cache.putIfAbsent(pkg, e) }
        return read.size
    }

    private fun saveDiskCache() {
        val key = diskKey ?: return
        runCatching { diskCache.write(key, HashMap(cache)) }.onFailure { Log.w(DeviceRepository.PERF, "Could not write the Library cache", it) }
    }

    private class Hit(val ri: ResolveInfo, val category: String)

    /** First exported launch activity per package, in the order the OS picks them: INFO, LAUNCHER, then Oculus VR. */
    private fun launchHits(): Map<String, Hit> {
        val flags = PackageManager.ResolveInfoFlags.of(
            (PackageManager.GET_RESOLVED_FILTER or PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS).toLong(),
        )
        val out = LinkedHashMap<String, Hit>()
        for (category in listOf(Intent.CATEGORY_INFO, Intent.CATEGORY_LAUNCHER, AppClassifier.CATEGORY_VR)) {
            val list = runCatching { pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(category), flags) }
                .onFailure { Log.w("Q2I", "Could not list $category activities", it) }
                .getOrDefault(emptyList())
            for (ri in list) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg == context.packageName || pkg in out || !ri.activityInfo.exported || !Commands.isValidPackage(pkg)) continue
                out[pkg] = Hit(ri, category)
            }
        }
        return out
    }

    private fun readStatic(pkg: String, a: ApplicationInfo, hit: Hit, system: Boolean, updatedAt: Long): LibraryCacheEntry {
        val label = runCatching { a.loadLabel(pm).toString().trim() }.getOrNull()
            ?.takeIf { it.isNotEmpty() && !Commands.isValidPackage(it) } ?: nameFromPackage(pkg)
        val categories = hit.ri.filter?.categoriesIterator()?.asSequence()?.toSet().orEmpty() + hit.category
        val vrMode = runCatching {
            pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong() or MATCH_ANY))
                .metaData?.getString(AppClassifier.VR_MODE_META)
        }.getOrNull()
        val headTracking = runCatching {
            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_CONFIGURATIONS.toLong() or MATCH_ANY))
                .reqFeatures.orEmpty().any { it.name == AppClassifier.HEAD_TRACKING && it.flags and FeatureInfo.FLAG_REQUIRED != 0 }
        }.getOrDefault(false)
        val installer = try {
            pm.getInstallSourceInfo(pkg).installingPackageName
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }
        return LibraryCacheEntry(updatedAt, label, AppClassifier.kind(categories, vrMode, headTracking), AppClassifier.source(pkg, system, installer))
    }

    private fun readSlow(pkgs: Set<String>) {
        lastUsed = if (!hasUsageAccess()) emptyMap() else runCatching {
            val usm = context.getSystemService(UsageStatsManager::class.java)
            val now = clock.instant()
            usm.queryAndAggregateUsageStats(now.minus(Duration.ofDays(365)).toEpochMilli(), now.toEpochMilli())
                .mapValues { it.value.lastTimeVisible }.filterValues { it > 0 }.mapValues { Instant.ofEpochMilli(it.value) }
        }.onFailure { Log.w(DeviceRepository.PERF, "Could not read usage stats", it) }.getOrDefault(emptyMap())
        val storage = context.getSystemService(StorageStatsManager::class.java)
        sizes = pkgs.mapNotNull { pkg ->
            runCatching { storage.queryStatsForPackage(StorageManager.UUID_DEFAULT, pkg, Process.myUserHandle()) }.getOrNull()
                ?.let { pkg to it.appBytes + it.dataBytes }
        }.toMap()
        slowAt = SystemClock.elapsedRealtime()
    }

    /**
     * Some apps (often demos) have no label, so Android shows the package name. A readable stand-in from its last
     * part: "com.beatgames.beatsaber.demo" → "Beatsaber Demo", "unity.SUPERHOT_Team.SUPERHOT_VR_Demo" → "SUPERHOT VR Demo".
     */
    private fun nameFromPackage(pkg: String): String {
        val parts = pkg.split('.')
        val generic = setOf("demo", "app", "vr", "quest", "oculus", "android", "game", "free", "lite")
        val tail = if (parts.size >= 2 && parts.last().lowercase() in generic) parts.takeLast(2) else parts.takeLast(1)
        return tail.joinToString(" ") { it.replace('_', ' ') }.split(' ').filter { it.isNotEmpty() }
            .joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } }
    }

    private fun isDebuggable() = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    private companion object {
        const val MATCH_ANY = (PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS).toLong()
    }
}
