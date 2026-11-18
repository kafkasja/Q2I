package dev.q2i.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.text.Normalizer
import java.time.Duration
import java.time.Instant

/** VR = immersive app; PANEL = 2D app in a window. */
@Serializable
enum class AppKind { @SerialName("vr") VR, @SerialName("panel") PANEL }

@Serializable
enum class AppSource { @SerialName("store") STORE, @SerialName("sideloaded") SIDELOADED, @SerialName("meta") META }

/** One launchable app as the Library shows it. Built in the app from PackageManager; pure data here. */
data class LibraryApp(
    val pkg: String,
    val label: String,
    val kind: AppKind,
    val source: AppSource,
    /** False when the package is turned off (pm disable-user); shown with "Turn on to play". */
    val enabled: Boolean = true,
    val installedAt: Instant? = null,
    /** PackageInfo.lastUpdateTime; part of the cover cache key. */
    val updatedAtMs: Long = 0,
    /** UsageStats lastTimeVisible, when usage access is granted. */
    val lastUsed: Instant? = null,
    /** App + data bytes; null until the slow load has read it. */
    val sizeBytes: Long? = null,
)

@Serializable
enum class LibrarySort {
    @SerialName("name") NAME,
    @SerialName("last_played") LAST_PLAYED,
    @SerialName("size") SIZE,
    @SerialName("installed") INSTALLED,
}

@Serializable
enum class LibraryFilter {
    @SerialName("all") ALL,
    @SerialName("vr") VR,
    @SerialName("panel") PANEL,
    @SerialName("sideloaded") SIDELOADED,
    @SerialName("meta") META,
    @SerialName("hidden") HIDDEN,
}

@Serializable
data class LibraryAppPrefs(
    val favourite: Boolean = false,
    val hidden: Boolean = false,
    /** null = follow the global clean-launch switch. */
    val cleanLaunch: Boolean? = null,
    val customCover: Boolean = false,
    /** ISO-8601 instant of the last launch from Q2I. */
    val lastLaunchedAt: String? = null,
    val launchCount: Int = 0,
)

@Serializable
data class CleanLaunchSettings(
    /** Clean launch for every game unless the game says otherwise. */
    val enabled: Boolean = false,
    /** Stop running Meta apps the catalog marks optional (Store, People, Explore, Tips…). */
    val stopMetaApps: Boolean = true,
    /** `am kill-all`: closes cached (idle) background processes only. */
    val closeIdleApps: Boolean = true,
    /** Third-party apps the user chose to stop before a game. */
    val alsoStop: List<String> = emptyList(),
)

@Serializable
data class CleanLaunchRecord(
    val at: String,
    val pkg: String,
    val stopped: List<String> = emptyList(),
    val failed: List<String> = emptyList(),
    val idleClosed: Boolean = false,
    val memBeforeBytes: Long? = null,
    val memAfterBytes: Long? = null,
) {
    val freedBytes: Long? get() = if (memBeforeBytes != null && memAfterBytes != null) memAfterBytes - memBeforeBytes else null
}

/** library.json: Library preferences only (no device state, so nothing for the restore scripts). */
@Serializable
data class LibraryFile(
    val schema: Int = 1,
    val apps: Map<String, LibraryAppPrefs> = emptyMap(),
    val cleanLaunch: CleanLaunchSettings = CleanLaunchSettings(),
    val sort: LibrarySort = LibrarySort.NAME,
    val filter: LibraryFilter = LibraryFilter.ALL,
    val lastCleanLaunch: CleanLaunchRecord? = null,
) {
    fun prefs(pkg: String): LibraryAppPrefs = apps[pkg] ?: LibraryAppPrefs()

    /** Returns a copy with [pkg]'s prefs changed; entries that are back to defaults are dropped. */
    fun withPrefs(pkg: String, change: (LibraryAppPrefs) -> LibraryAppPrefs): LibraryFile {
        val next = change(prefs(pkg))
        return copy(apps = if (next == LibraryAppPrefs()) apps - pkg else apps + (pkg to next))
    }

    fun cleanLaunchFor(pkg: String): Boolean = prefs(pkg).cleanLaunch ?: cleanLaunch.enabled
}

object AppClassifier {
    const val CATEGORY_VR = "com.oculus.intent.category.VR"
    const val CATEGORY_2D = "com.oculus.intent.category.2D"
    const val VR_MODE_META = "com.samsung.android.vr.application.mode"
    const val HEAD_TRACKING = "android.hardware.vr.headtracking"
    const val STORE_INSTALLER = "com.oculus.ocms"

    /**
     * VR when the launch filter has the Oculus VR category, or the app declares a VR mode (`vr_only` / `dual`), or
     * head tracking is a required feature. Everything else is a 2D panel app. [launchCategories] = categories of the
     * intent filter that resolved the launch activity.
     */
    fun kind(launchCategories: Set<String>, vrModeMeta: String?, requiresHeadTracking: Boolean): AppKind = when {
        CATEGORY_VR in launchCategories -> AppKind.VR
        vrModeMeta == "vr_only" || vrModeMeta == "dual" -> AppKind.VR
        requiresHeadTracking -> AppKind.VR
        else -> AppKind.PANEL
    }

    fun source(pkg: String, isSystem: Boolean, installer: String?): AppSource = when {
        isSystem || DebloatEngine.isMetaPackage(pkg) -> AppSource.META
        installer == STORE_INSTALLER -> AppSource.STORE
        else -> AppSource.SIDELOADED
    }
}

/**
 * Which launchable packages the Library lists. Setup flows, tutorials, home environments and system panels (Settings,
 * Accounts Center, Meta's own library panel) have launch activities but are not something to play or open from a
 * game library, so they are left out. User-facing Meta apps (Browser, TV, Store, Horizon Worlds, Explore, Gallery,
 * Media Player, Files, Fitness, People) stay.
 */
object LibraryVisibility {
    /** Catalog categories that never belong in the Library. */
    val HIDDEN_CATEGORIES = setOf("setup", "environment", "system")

    /** Catalog entries outside those categories that are still setup or internal tools. */
    val HIDDEN_PACKAGES = setOf(
        "com.oculus.MiramarSetupRetail",
        "com.meta.environment.prod.nuxd",
        "com.oculus.vrprivacycheckup",
        "com.meta.automation.pauldron.vr",
        "com.oculus.appautomation",
        "com.oculus.cvp",
        "com.oculus.mrds",
        "com.meta.hpiassets",
        "com.meta.linktabula.viewer",
    )

    /** Meta packages without a catalog entry whose name says they are setup, a tutorial or an environment. */
    private val hiddenNameParts = listOf("setup", "nux", "tutorial", "education", ".env.", ".environment.")

    /**
     * True when [pkg] should be listed. [entry] is its catalog entry (null when the catalog lacks it or there is no
     * catalog for this build); [meta] = the package is Meta's or part of the system image.
     */
    fun listed(pkg: String, entry: CatalogEntry?, meta: Boolean): Boolean = when {
        pkg in HIDDEN_PACKAGES -> false
        entry != null -> entry.category !in HIDDEN_CATEGORIES
        meta -> pkg.lowercase().let { id -> hiddenNameParts.none { it in id } }
        else -> true
    }
}

/** One cached label + kind + source, valid while the package's lastUpdateTime is [updatedAt]. */
@Serializable
data class LibraryCacheEntry(val updatedAt: Long, val label: String, val kind: AppKind, val source: AppSource)

/**
 * library-cache.json: what PackageManager said about each launchable app, so a cold start does not read every label
 * again. [key] names what the entries depend on besides the package (Q2I's own build and the locale); a different key
 * or [schema] makes the whole file stale.
 */
@Serializable
data class LibraryCacheFile(
    val schema: Int = SCHEMA,
    val key: String = "",
    val apps: Map<String, LibraryCacheEntry> = emptyMap(),
) {
    companion object {
        /** Bump when the cached fields or the rules that compute them change. */
        const val SCHEMA = 1
    }
}

object LibrarySearch {
    private val marks = Regex("\\p{Mn}+")
    private val nonAlnum = Regex("[^a-z0-9]+")

    /** Lowercase, accents removed, punctuation → single spaces ("Blade & Sorcery" → "blade sorcery"). */
    fun normalize(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD).replace(marks, "").lowercase().replace(nonAlnum, " ").trim()

    /**
     * Higher is better; null = no match. Exact 100, label prefix 80, word prefix 60, initials 50 ("bs" → Beat Saber,
     * at least 2 letters), label substring 40, package substring 20. Blank query matches everything with 0.
     */
    fun score(query: String, label: String, pkg: String): Int? {
        val q = normalize(query)
        if (q.isEmpty()) return 0
        val l = normalize(label)
        val words = l.split(' ').filter { it.isNotEmpty() }
        val compactQ = q.replace(" ", "")
        return when {
            l == q -> 100
            l.startsWith(q) -> 80
            words.any { it.startsWith(q) } -> 60
            compactQ.length >= 2 && words.joinToString("") { it.take(1) }.startsWith(compactQ) -> 50
            q in l -> 40
            compactQ in pkg.lowercase() -> 20
            else -> null
        }
    }
}

data class LibraryView(
    /** Non-Meta apps played in the last [LibraryQuery.RECENT_DAYS] days, newest first, at most [LibraryQuery.RECENT_MAX]. Empty while searching. */
    val recent: List<LibraryApp>,
    /** By label. Empty while searching. */
    val favourites: List<LibraryApp>,
    /** The filtered, searched and sorted list. */
    val all: List<LibraryApp>,
    val counts: Map<LibraryFilter, Int>,
) {
    companion object {
        val EMPTY = LibraryView(emptyList(), emptyList(), emptyList(), emptyMap())
    }
}

object LibraryQuery {
    const val RECENT_DAYS = 30L
    const val RECENT_MAX = 8

    /** Latest of UsageStats "last visible" and Q2I's own last launch. */
    fun lastPlayed(app: LibraryApp, prefs: LibraryAppPrefs): Instant? {
        val own = prefs.lastLaunchedAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
        return listOfNotNull(app.lastUsed, own).maxOrNull()
    }

    fun matches(app: LibraryApp, prefs: LibraryAppPrefs, filter: LibraryFilter): Boolean = when (filter) {
        LibraryFilter.HIDDEN -> prefs.hidden
        LibraryFilter.ALL -> !prefs.hidden
        LibraryFilter.VR -> !prefs.hidden && app.kind == AppKind.VR
        LibraryFilter.PANEL -> !prefs.hidden && app.kind == AppKind.PANEL
        LibraryFilter.SIDELOADED -> !prefs.hidden && app.source == AppSource.SIDELOADED
        LibraryFilter.META -> !prefs.hidden && app.source == AppSource.META
    }

    fun build(apps: List<LibraryApp>, file: LibraryFile, query: String, filter: LibraryFilter, sort: LibrarySort, now: Instant): LibraryView {
        val searching = query.isNotBlank()
        val counts = LibraryFilter.entries.associateWith { f -> apps.count { matches(it, file.prefs(it.pkg), f) } }
        val scored = apps.mapNotNull { a ->
            if (!matches(a, file.prefs(a.pkg), filter)) return@mapNotNull null
            LibrarySearch.score(query, a.label, a.pkg)?.let { a to it }
        }
        val byName = compareBy<LibraryApp, String>(String.CASE_INSENSITIVE_ORDER) { it.label }
        val sorted: List<LibraryApp> = if (searching) {
            scored.sortedWith(compareByDescending<Pair<LibraryApp, Int>> { it.second }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.first.label })
                .map { it.first }
        } else {
            val list = scored.map { it.first }
            when (sort) {
                LibrarySort.NAME -> list.sortedWith(byName)
                LibrarySort.LAST_PLAYED ->
                    list.sortedWith(compareByDescending<LibraryApp> { lastPlayed(it, file.prefs(it.pkg)) ?: Instant.EPOCH }.then(byName))
                LibrarySort.SIZE -> list.sortedWith(compareByDescending<LibraryApp> { it.sizeBytes ?: -1L }.then(byName))
                LibrarySort.INSTALLED -> list.sortedWith(compareByDescending<LibraryApp> { it.installedAt ?: Instant.EPOCH }.then(byName))
            }
        }
        if (searching || filter == LibraryFilter.HIDDEN) return LibraryView(emptyList(), emptyList(), sorted, counts)
        val visible = apps.filter { !file.prefs(it.pkg).hidden }
        val cutoff = now.minus(Duration.ofDays(RECENT_DAYS))
        // Meta's own panels (Store, Navigator, Settings…) are opened all the time; they are not something to continue.
        val recent = visible.filter { it.source != AppSource.META }.mapNotNull { a -> lastPlayed(a, file.prefs(a.pkg))?.takeIf { it.isAfter(cutoff) }?.let { a to it } }
            .sortedByDescending { it.second }.take(RECENT_MAX).map { it.first }
        val favourites = visible.filter { file.prefs(it.pkg).favourite }.sortedWith(byName)
        return LibraryView(recent, favourites, sorted, counts)
    }
}
