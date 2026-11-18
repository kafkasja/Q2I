package dev.q2i.core

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/** Parsers for [DiagCommand] output. All pure; they never throw and return null/empty for output they don't recognize. */
object DiagParsers {
    private fun lines(s: String): List<String> = s.lines().map { it.trimEnd('\r') }

    private val temperature = Regex("""Temperature\{mValue=([-\d.]+|NaN), mType=(-?\d+), mName=([^,]+), mStatus=(-?\d+)\}""")
    private val thermalStatus = Regex("""^Thermal Status: (\d+)""")

    /** `dumpsys thermalservice`: only the "Current temperatures from HAL:" block (the "Cached" block is older). */
    fun thermal(stdout: String): ThermalSnapshot? {
        val all = lines(stdout)
        val status = all.firstNotNullOfOrNull { thermalStatus.find(it)?.groupValues?.get(1)?.toIntOrNull() }
        val start = all.indexOfFirst { it.startsWith("Current temperatures from HAL") }
        val readings = mutableListOf<ThermalReading>()
        if (start >= 0) {
            for (line in all.drop(start + 1)) {
                if (!line.startsWith(" ") && !line.startsWith("\t")) break
                val m = temperature.find(line) ?: continue
                val c = m.groupValues[1].toDoubleOrNull() ?: continue
                val kind = when (m.groupValues[2].toIntOrNull()) {
                    0 -> SensorKind.CPU
                    1 -> SensorKind.GPU
                    2 -> SensorKind.BATTERY
                    3 -> SensorKind.SKIN
                    else -> SensorKind.OTHER
                }
                readings += ThermalReading(m.groupValues[3], kind, c, m.groupValues[4].toIntOrNull() ?: 0)
            }
        }
        if (status == null && readings.isEmpty()) return null
        return ThermalSnapshot(status ?: -1, readings)
    }

    private val header = Regex("""^(\w[\w ]*): (.+)$""")
    private val event = Regex("""^\s+(\d\d:\d\d:\d\d\.\d+) \(([\d.]+)s ago\) - (.+)$""")

    /** `dumpsys vrpowermanager`. */
    fun vrPower(stdout: String): VrPower? {
        val values = mutableMapOf<String, String>()
        val events = mutableListOf<VrPowerEvent>()
        for (line in lines(stdout)) {
            val e = event.find(line)
            if (e != null) {
                val ago = e.groupValues[2].toDoubleOrNull() ?: continue
                events += VrPowerEvent(e.groupValues[1], ago, e.groupValues[3].trim())
                continue
            }
            header.find(line)?.let { values.putIfAbsent(it.groupValues[1].trim(), it.groupValues[2].trim()) }
        }
        val autoSleep = values["AutoSleepTime"]?.let { Regex("""^(\d+)""").find(it)?.groupValues?.get(1)?.toLongOrNull() }
        val disabled = values["isAutosleepDisabled"]?.toBooleanStrictOrNull()
        val proximity = values["Virtual proximity state"]
        val state = values["State"]
        if (autoSleep == null && disabled == null && proximity == null && state == null) return null
        return VrPower(autoSleep, disabled, proximity, state, events)
    }

    /** `content call … GET_PROPERTY` → `Result: Bundle[{k=v, …}]`. */
    fun rcProps(stdout: String): RcProps? {
        val body = Regex("""Bundle\[\{(.*)\}\]""").find(stdout)?.groupValues?.get(1) ?: return null
        val map = body.split(",").mapNotNull { kv ->
            val i = kv.indexOf('=')
            if (i <= 0) null else kv.substring(0, i).trim() to kv.substring(i + 1).trim()
        }.toMap()
        return RcProps(map["disable_autosleep"]?.toBooleanStrictOrNull(), map["set_proximity_close"]?.toBooleanStrictOrNull())
    }

    // The adj column can contain a modifier with or without a space: "cch+ 5", "cch+15", "psvc  +699", "fg + 1".
    private val lruLine = Regex("""^\s+#\s*\d+: (\S+)\s+(?:\+?\s*\d+\s+)?(\S+)\s+\S+\s+(\d+):([^/]+)/(\S+)""")

    /** `dumpsys activity lru`. Header lines ("Activities:", "Other:") are skipped. */
    fun lru(stdout: String): List<LruEntry> = lines(stdout).mapNotNull { line ->
        val m = lruLine.find(line) ?: return@mapNotNull null
        val pid = m.groupValues[3].toIntOrNull() ?: return@mapNotNull null
        LruEntry(m.groupValues[1], m.groupValues[2], pid, m.groupValues[4])
    }

    /** Meta processes (same prefix rule as Parsers.metaProcessCount), split active / cached. */
    fun metaProcesses(entries: List<LruEntry>): MetaProcessCount {
        val meta = entries.filter { Parsers.metaProcessCount(listOf(it.process)) == 1 }
        return MetaProcessCount(active = meta.count { !it.cached }, cached = meta.count { it.cached })
    }

    private val controller = Regex("""Type:\s+(\w+), Model: (\w+).*?Battery:\s+(\d+)%.*?Status: (\w+)""")

    /** `dumpsys OVRRemoteService`: one entry per paired controller. */
    fun controllers(stdout: String): List<ControllerBattery> = lines(stdout).mapNotNull { line ->
        val m = controller.find(line) ?: return@mapNotNull null
        val pct = m.groupValues[3].toIntOrNull() ?: return@mapNotNull null
        ControllerBattery(m.groupValues[1], m.groupValues[2], pct, m.groupValues[4])
    }

    /** `dumpsys diskstats`. */
    fun diskStats(stdout: String): DiskStats? {
        val all = lines(stdout)
        fun value(key: String): String? = all.firstOrNull { it.startsWith("$key: ") }?.substringAfter(": ")?.trim()
        fun long(key: String): Long? = value(key)?.toLongOrNull()
        val app = long("App Size") ?: return null
        val free = all.firstNotNullOfOrNull { Regex("""^Data-Free: (\d+)K / (\d+)K total""").find(it) }
        val names = value("Package Names")?.let { runCatching { Json.decodeFromString(ListSerializer(String.serializer()), it) }.getOrNull() }
        val caches = value("Cache Sizes")?.let { runCatching { Json.decodeFromString(ListSerializer(Long.serializer()), it) }.getOrNull() }
        val byPkg = if (names != null && caches != null && names.size == caches.size) names.zip(caches).toMap() else emptyMap()
        return DiskStats(
            appBytes = app,
            appDataBytes = long("App Data Size") ?: 0,
            appCacheBytes = long("App Cache Size") ?: 0,
            photosBytes = long("Photos Size") ?: 0,
            videosBytes = long("Videos Size") ?: 0,
            otherBytes = long("Other Size") ?: 0,
            dataFreeBytes = free?.groupValues?.get(1)?.toLongOrNull()?.times(1024),
            dataTotalBytes = free?.groupValues?.get(2)?.toLongOrNull()?.times(1024),
            cacheByPackage = byPkg,
        )
    }

    private val whitelistKinds = setOf("system", "system-excidle", "user")

    /** `dumpsys deviceidle whitelist`: lines `<system|system-excidle|user>,<pkg>,<uid>` → package set (any list). */
    fun idleWhitelist(stdout: String): Set<String> = lines(stdout).mapNotNull { line ->
        val f = line.trim().split(",")
        if (f.size == 3 && f[0] in whitelistKinds && f[2].toIntOrNull() != null) f[1] else null
    }.toSet()

    private val duLine = Regex("""^(\d+)\s+/sdcard/Android/(data|obb)/([^/\s]+)/?\s*$""")

    /** `du -sk …` lines `<KiB>\t/sdcard/Android/<data|obb>/<name>`; names that are not valid package names are dropped. */
    fun androidFolders(stdout: String): List<FolderSize> = lines(stdout).mapNotNull { line ->
        val m = duLine.find(line) ?: return@mapNotNull null
        val kib = m.groupValues[1].toLongOrNull() ?: return@mapNotNull null
        val pkg = m.groupValues[3]
        if (runCatching { Commands.requireValid(pkg) }.isFailure) return@mapNotNull null
        FolderSize(if (m.groupValues[2] == "data") AndroidRoot.DATA else AndroidRoot.OBB, pkg, kib * 1024)
    }
}
