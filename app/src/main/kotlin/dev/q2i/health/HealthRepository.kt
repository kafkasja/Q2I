package dev.q2i.health

import android.app.ActivityManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import dev.q2i.bridge.Bridge
import dev.q2i.core.AppInfo
import dev.q2i.core.BackgroundRanker
import dev.q2i.core.BatteryNow
import dev.q2i.core.Catalog
import dev.q2i.core.Change
import dev.q2i.core.ChangeKind
import dev.q2i.core.Checkin
import dev.q2i.core.CheckinReport
import dev.q2i.core.CleanupItem
import dev.q2i.core.CleanupKind
import dev.q2i.core.DebloatEngine
import dev.q2i.core.DiagCommand
import dev.q2i.core.DiagParsers
import dev.q2i.core.DiagnosticsReader
import dev.q2i.core.DiagnosticsSnapshot
import dev.q2i.core.DrainAnalyzer
import dev.q2i.core.FolderSize
import dev.q2i.core.HealthStore
import dev.q2i.core.MemoryNow
import dev.q2i.core.QUEST2_DESIGN_MAH
import dev.q2i.core.Risk
import dev.q2i.core.SharedFile
import dev.q2i.core.SourceKind
import dev.q2i.core.StorageScan
import dev.q2i.core.ThermalSnapshot
import dev.q2i.core.TimeRange
import dev.q2i.core.ControllerAlert
import dev.q2i.core.ControllerAnalyzer
import dev.q2i.core.ControllerReading
import dev.q2i.core.HealthAlert
import dev.q2i.core.HealthAlerts
import dev.q2i.core.PowerEvent
import dev.q2i.core.PowerEventType
import dev.q2i.core.SessionReport
import dev.q2i.core.StandbyAnalyzer
import dev.q2i.core.StandbyReport
import dev.q2i.core.WifiCheck
import dev.q2i.core.WifiNow
import dev.q2i.core.WifiReport
import android.net.wifi.WifiManager
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.time.Clock

data class SnapshotResult(
    val snapshot: DiagnosticsSnapshot,
    /** Null value = no source could provide the command. */
    val sources: Map<DiagCommand, SourceKind?>,
    val errors: List<String>,
    /** Foreground intervals used for drain classification (null without usage access). */
    val activity: List<TimeRange>?,
)

data class Guards(
    val standby: StandbyReport?,
    val controllerHistory: List<ControllerReading>,
    val controllerAlerts: List<ControllerAlert>,
    /** Newest first. */
    val sessions: List<SessionReport>,
    val alerts: List<HealthAlert>,
)

data class DeleteResult(val deleted: List<CleanupItem>, val failed: List<Pair<CleanupItem, String>>, val freedBytes: Long?)

/** Builds the diagnostics snapshot from the Android APIs and the [reader] chain; owns the shared-file scan and deletes. */
class HealthRepository(
    private val context: Context,
    private val reader: DiagnosticsReader,
    private val bridge: Bridge,
    private val health: HealthStore,
    private val catalog: Catalog?,
    private val engine: DebloatEngine,
    private val clock: Clock,
) {
    /** Last leftover scan (ANDROID_FOLDERS is slow, so it runs only when the user asks). */
    @Volatile var leftovers: List<CleanupItem>? = null
        private set

    /** Duplicate APKs found by the last explicit "Find duplicates". */
    @Volatile var duplicates: List<CleanupItem> = emptyList()
        private set

    val designMah: Int? get() = if (Build.DEVICE == "hollywood") QUEST2_DESIGN_MAH else null

    /** Values that need no shell: shown immediately. */
    fun quick(showExperimental: Boolean): DiagnosticsSnapshot {
        val now = clock.instant().epochSecond
        val battery = BatterySampler.now(context)
        val samples = health.samples.readSince(now - 7 * 86_400)
        val activity = activity(now - 7 * 86_400)
        return DiagnosticsSnapshot(
            takenAtEpochS = now,
            bridgeConnected = bridge.isConnected,
            battery = battery,
            checkin = null,
            thermal = appThermal(),
            vrPower = null, rc = null, meta = null,
            memory = memory(),
            controllers = null, disk = null,
            freeBytes = runCatching { freeBytes() }.getOrNull(),
            exempt = null, offenders = null,
            sharedFiles = null, leftovers = null,
            drain = drain(samples, battery, null, activity, now),
            showExperimental = showExperimental,
            designMah = designMah,
        )
    }

    /** Full snapshot. App-API parts always; command parts only when [reader] has a source. Never throws. */
    suspend fun snapshot(showExperimental: Boolean, apps: List<AppInfo>): SnapshotResult = withContext(Dispatchers.IO) {
        val errors = mutableListOf<String>()
        val sources = linkedMapOf<DiagCommand, SourceKind?>()
        suspend fun <T> cmd(c: DiagCommand, parse: (String) -> T?): T? {
            val out = try {
                reader.read(c)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errors += "${c.name}: ${e.message ?: e::class.simpleName}"
                null
            }
            sources[c] = out?.source
            return out?.let { o -> runCatching { parse(o.stdout) }.onFailure { errors += "${c.name}: ${it.message}" }.getOrNull() }
        }
        fun <T> app(what: String, block: () -> T?): T? =
            runCatching(block).onFailure { errors += "$what: ${it.message}" }.getOrNull()

        val now = clock.instant().epochSecond
        val battery = app("battery") { BatterySampler.now(context) }
        // Sequential on purpose: the bridge serializes commands anyway, and the order stays predictable.
        val checkin = cmd(DiagCommand.BATTERYSTATS) { Checkin.parse(it) }
        val thermalCmd = cmd(DiagCommand.THERMAL) { DiagParsers.thermal(it) }
        val vrPower = cmd(DiagCommand.VRPOWER) { DiagParsers.vrPower(it) }
        val rc = cmd(DiagCommand.RC_PROPS) { DiagParsers.rcProps(it) }
        val meta = cmd(DiagCommand.LRU) { DiagParsers.lru(it).takeIf { l -> l.isNotEmpty() }?.let(DiagParsers::metaProcesses) }
        val controllers = cmd(DiagCommand.CONTROLLERS) { DiagParsers.controllers(it) }
        controllers?.let { ControllerSampler.record(context, it) }
        val disk = cmd(DiagCommand.DISKSTATS) { DiagParsers.diskStats(it) }
        val exempt = cmd(DiagCommand.IDLE_WHITELIST) { DiagParsers.idleWhitelist(it).takeIf { s -> s.isNotEmpty() } }

        val thermal = thermalCmd ?: app("thermal") { appThermal() }
        val activity = app("usage") { activity(now - 7 * 86_400) }
        val samples = app("history") { health.samples.readSince(now - 7 * 86_400) }.orEmpty()
        val offenders = checkin?.let { c -> app("background") { offenders(c, exempt.orEmpty(), apps) } }
        val shared = app("files") { sharedItems() }

        val result = DiagnosticsSnapshot(
            takenAtEpochS = now,
            bridgeConnected = bridge.isConnected,
            battery = battery,
            checkin = checkin,
            thermal = thermal,
            vrPower = vrPower,
            rc = rc,
            meta = meta,
            memory = app("memory") { memory() },
            controllers = controllers,
            disk = disk,
            freeBytes = app("free space") { freeBytes() },
            exempt = exempt,
            offenders = offenders,
            sharedFiles = shared,
            leftovers = leftovers,
            drain = drain(samples, battery, checkin, activity, now),
            showExperimental = showExperimental,
            designMah = designMah,
            sources = sources.mapNotNull { (k, v) -> v?.let { k to it } }.toMap(),
        )
        android.util.Log.i("Q2I", "Health sources: " + sources.entries.joinToString { "${it.key}=${it.value ?: "none"}" } +
            if (errors.isEmpty()) "" else "; errors: ${errors.joinToString()}")
        SnapshotResult(result, sources, errors, activity)
    }

    private fun drain(samples: List<dev.q2i.core.BatterySample>, battery: BatteryNow?, checkin: CheckinReport?, activity: List<TimeRange>?, now: Long) =
        DrainAnalyzer.capacityMah(checkin?.learnedMah, battery, designMah).let { cap ->
            DrainAnalyzer.summarize(DrainAnalyzer.segments(samples, cap, activity), cap, now - 7 * 86_400, now)
        }

    private fun offenders(c: CheckinReport, exempt: Set<String>, apps: List<AppInfo>) = BackgroundRanker.rank(
        report = c,
        exempt = exempt,
        sleepRefusal = { pkg ->
            val userApp = apps.firstOrNull { it.pkg == pkg }?.isUserApp == true
            engine.refusal(Change(pkg, pkg, ChangeKind.SLEEP, "", Risk.LOW, userApp = userApp))
        },
        foreground = apps.filter { !it.foreground7d.isZero }.map { it.pkg }.toSet(),
        overridden = engine.overriddenPackages(),
    )

    /** Thermal status from PowerManager (no per-sensor temperatures without a shell). */
    private fun appThermal(): ThermalSnapshot? =
        context.getSystemService(PowerManager::class.java)?.currentThermalStatus?.let { ThermalSnapshot(it, emptyList()) }

    private fun memory(): MemoryNow {
        val am = context.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return MemoryNow(mi.totalMem, mi.availMem, mi.lowMemory)
    }

    /**
     * Foreground intervals of packages other than Horizon Home (vrshell / systemux) over [fromEpochS, now],
     * or null without usage access.
     */
    fun activity(fromEpochS: Long): List<TimeRange>? {
        val ops = context.getSystemService(android.app.AppOpsManager::class.java)
        val mode = ops.unsafeCheckOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName)
        if (mode != android.app.AppOpsManager.MODE_ALLOWED) return null
        val usm = context.getSystemService(UsageStatsManager::class.java) ?: return null
        val end = clock.millis()
        val events = usm.queryEvents(fromEpochS * 1000, end)
        val open = mutableMapOf<String, Long>()
        val out = mutableListOf<TimeRange>()
        val e = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            val pkg = e.packageName ?: continue
            if (pkg in HOME_PACKAGES || pkg == context.packageName) continue
            when (e.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> open.putIfAbsent(pkg, e.timeStamp)
                UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED ->
                    open.remove(pkg)?.let { out += TimeRange(it / 1000, e.timeStamp / 1000) }
            }
        }
        open.values.forEach { out += TimeRange(it / 1000, end / 1000) }
        return out
    }

    /** Screen on/off, shutdown and startup since [fromEpochS] (UsageStats keeps several days), or null without usage access. */
    fun powerEvents(fromEpochS: Long): List<PowerEvent>? {
        val ops = context.getSystemService(android.app.AppOpsManager::class.java)
        val mode = ops.unsafeCheckOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName)
        if (mode != android.app.AppOpsManager.MODE_ALLOWED) return null
        val usm = context.getSystemService(UsageStatsManager::class.java) ?: return null
        val events = usm.queryEvents(fromEpochS * 1000, clock.millis())
        val out = mutableListOf<PowerEvent>()
        val e = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            val type = when (e.eventType) {
                UsageEvents.Event.SCREEN_INTERACTIVE -> PowerEventType.AWAKE
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> PowerEventType.ASLEEP
                UsageEvents.Event.DEVICE_SHUTDOWN -> PowerEventType.SHUTDOWN
                UsageEvents.Event.DEVICE_STARTUP -> PowerEventType.STARTUP
                else -> null
            } ?: continue
            out += PowerEvent(e.timeStamp / 1000, type)
        }
        return out
    }

    /** The current Wi-Fi link from WifiManager plus the connection history (DUMP or the system connection). */
    suspend fun wifi(): Pair<WifiReport, SourceKind> = withContext(Dispatchers.IO) {
        val wm = context.applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val info = wm?.connectionInfo
        val connected = wm?.isWifiEnabled == true && info != null && info.networkId != -1 && info.frequency > 0
        val now = WifiNow(
            connected = connected,
            frequencyMhz = info?.frequency?.takeIf { connected && it > 0 },
            rssiDbm = info?.rssi?.takeIf { connected && it > -127 && it < 0 },
            linkMbps = info?.linkSpeed?.takeIf { connected && it > 0 },
            standard = info?.wifiStandard?.takeIf { connected && it > 0 },
        )
        val out = runCatching { reader.read(DiagCommand.WIFI_EVENTS) }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        val nowS = clock.instant().epochSecond
        val events = out?.let { WifiCheck.parseEvents(it.stdout, nowS, ZoneId.systemDefault()) }
        WifiCheck.check(now, events, nowS) to (out?.source ?: SourceKind.APP)
    }

    /** Sleep guard, controller history and the newest game session, from files Q2I already keeps. */
    fun guards(s: DiagnosticsSnapshot, activity: List<TimeRange>?): Guards {
        val now = s.takenAtEpochS
        val samples = health.samples.readSince(now - StandbyAnalyzer.LOOKBACK_S - 86_400)
        val cap = DrainAnalyzer.capacityMah(s.checkin?.learnedMah, s.battery, designMah)
        val power = runCatching { powerEvents(now - StandbyAnalyzer.LOOKBACK_S - 2 * 86_400) }.getOrNull()
        val standby = StandbyAnalyzer.latest(samples, activity, power, cap, now, ZoneId.systemDefault())
        val readings = runCatching { HealthFiles.controllers(context).readSince(now - 7 * 86_400) }.getOrDefault(emptyList())
        val ctrlAlerts = ControllerAnalyzer.alerts(readings, activity, now)
        val sessions = runCatching { HealthFiles.sessions(context).read() }.getOrDefault(emptyList())
        val alerts = HealthAlerts.from(standby, s.vrPower?.autoSleepMs, ctrlAlerts, sessions.lastOrNull(), ::label, now)
        return Guards(standby, readings, ctrlAlerts, sessions.takeLast(10).reversed(), alerts)
    }

    private val storageRoot: File get() = Environment.getExternalStorageDirectory()

    fun hasFileAccess(): Boolean = Environment.isExternalStorageManager()

    /** Shared storage listing (null without MANAGE_EXTERNAL_STORAGE). */
    fun sharedFiles(): Map<String, List<SharedFile>>? {
        if (!hasFileAccess()) return null
        return StorageScan.SHARED_ROOTS.associateWith { rel ->
            val dir = File(storageRoot, rel)
            dir.walkTopDown().maxDepth(if (rel == "Download") 1 else 3).filter { it.isFile }.map {
                SharedFile(it.canonicalPath, it.length(), it.lastModified() / 1000)
            }.toList()
        }
    }

    private fun sharedItems(): List<CleanupItem>? {
        val files = sharedFiles() ?: return null
        return StorageScan.recordings(files["Oculus/VideoShots"].orEmpty(), CleanupKind.RECORDING) +
            StorageScan.recordings(files["Oculus/Screenshots"].orEmpty(), CleanupKind.SCREENSHOT) +
            StorageScan.recordings(files["QuestAppVersionSwitcher/Backups"].orEmpty(), CleanupKind.OLD_BACKUP) +
            duplicates
    }

    /** SHA-256 of same-size APKs in Download; only on explicit user request. Returns the duplicates found. */
    suspend fun findDuplicates(): List<CleanupItem> = withContext(Dispatchers.IO) {
        val downloads = sharedFiles()?.get("Download").orEmpty()
        val hashed = StorageScan.duplicateCandidates(downloads).flatten().map { it to sha256(File(it.path)) }
        StorageScan.duplicates(hashed).also { duplicates = it }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private data class FolderScan(val atMs: Long, val folders: List<FolderSize>)
    @Volatile private var folderScan: FolderScan? = null

    /**
     * Android/data|obb folder sizes over the system connection (one `du`, 0.2 s on the headset); reuses a scan
     * younger than [maxAgeMs]. Null without a source. Health's leftover scan and Files' Storage share it.
     */
    suspend fun androidFolderSizes(maxAgeMs: Long = 60_000): List<FolderSize>? = withContext(Dispatchers.IO) {
        folderScan?.takeIf { clock.millis() - it.atMs < maxAgeMs }?.let { return@withContext it.folders }
        val out = reader.read(DiagCommand.ANDROID_FOLDERS) ?: return@withContext null
        DiagParsers.androidFolders(out.stdout).also { folderScan = FolderScan(clock.millis(), it) }
    }

    /** Lists Android/data|obb folders of apps that are no longer installed (always a fresh scan). */
    suspend fun scanLeftovers(): List<CleanupItem>? = withContext(Dispatchers.IO) {
        val folders = androidFolderSizes(maxAgeMs = 0) ?: return@withContext null
        StorageScan.leftovers(folders, installedPackages()).also { leftovers = it }
    }

    /** Forgets leftovers that were deleted. */
    fun dropLeftovers(deletedIds: Set<String>) {
        leftovers = leftovers?.filterNot { it.id in deletedIds }
    }

    /** Deletes confirmed shared files after the canonical-path check; returns what was deleted and the freed bytes. */
    suspend fun deleteSharedFiles(items: List<CleanupItem>): DeleteResult = withContext(Dispatchers.IO) {
        val root = storageRoot.canonicalPath
        val before = runCatching { freeBytes() }.getOrNull()
        val deleted = mutableListOf<CleanupItem>()
        val failed = mutableListOf<Pair<CleanupItem, String>>()
        for (item in items) {
            val path = item.path
            val canonical = path?.let { runCatching { File(it).canonicalPath }.getOrNull() }
            when {
                path == null || canonical == null -> failed += item to "not a file Q2I may delete"
                !StorageScan.isDeletableSharedPath(root, canonical) -> failed += item to "outside the folders Q2I may clean"
                !File(canonical).isFile -> failed += item to "already gone"
                File(canonical).delete() -> deleted += item
                else -> failed += item to "could not delete"
            }
        }
        val after = runCatching { freeBytes() }.getOrNull()
        val deletedIds = deleted.map { it.id }.toSet()
        duplicates = duplicates.filterNot { it.id in deletedIds }
        DeleteResult(deleted, failed, if (before != null && after != null) (after - before).coerceAtLeast(0) else null)
    }

    fun installedPackages(): Set<String> =
        context.packageManager.getInstalledPackages(PackageManager.PackageInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong()))
            .map { it.packageName }.toSet()

    fun freeBytes(): Long = StatFs(Environment.getDataDirectory().path).availableBytes

    fun totalBytes(): Long = StatFs(Environment.getDataDirectory().path).totalBytes

    fun label(pkg: String): String = catalog?.get(pkg)?.label ?: runCatching {
        context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    private companion object {
        val HOME_PACKAGES = setOf("com.oculus.vrshell", "com.oculus.systemux")
    }
}
