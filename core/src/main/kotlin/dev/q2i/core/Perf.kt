package dev.q2i.core

import kotlinx.serialization.Serializable
import java.time.Clock
import kotlin.math.abs
import kotlin.math.roundToInt

enum class PerfProp(val key: String, val allowed: Set<Int>) {
    REFRESH_RATE("debug.oculus.refreshRate", setOf(60, 72, 80, 90, 120)),
    CPU_LEVEL("debug.oculus.cpuLevel", (0..4).toSet()),
    GPU_LEVEL("debug.oculus.gpuLevel", (0..4).toSet()),
    FOVEATION_LEVEL("debug.oculus.foveation.level", (0..4).toSet()),
    FOVEATION_DYNAMIC("debug.oculus.foveation.dynamic", setOf(0, 1)),
    TEXTURE_WIDTH("debug.oculus.textureWidth", (512..3072).toSet()),
    TEXTURE_HEIGHT("debug.oculus.textureHeight", (512..3072).toSet());

    companion object {
        fun byKey(key: String): PerfProp? = entries.firstOrNull { it.key == key }
    }
}

@Serializable
data class PerfProfile(
    val refreshRate: Int? = null,
    val cpuLevel: Int? = null,
    val gpuLevel: Int? = null,
    val foveationLevel: Int? = null,
    val foveationDynamic: Boolean? = null,
    /** Eye-texture scale vs the Quest 2 default 1440 x 1584; one of [TEXTURE_SCALES]. */
    val textureScale: Double? = null,
) {
    /** Validated prop map; throws IllegalArgumentException on any value outside PerfProp.allowed. */
    fun props(): Map<PerfProp, Int> {
        val out = linkedMapOf<PerfProp, Int>()
        fun put(p: PerfProp, v: Int?) {
            if (v == null) return
            require(v in p.allowed) { "Value $v not allowed for ${p.key}" }
            out[p] = v
        }
        put(PerfProp.REFRESH_RATE, refreshRate)
        put(PerfProp.CPU_LEVEL, cpuLevel)
        put(PerfProp.GPU_LEVEL, gpuLevel)
        put(PerfProp.FOVEATION_LEVEL, foveationLevel)
        put(PerfProp.FOVEATION_DYNAMIC, foveationDynamic?.let { if (it) 1 else 0 })
        textureScale?.let { s ->
            require(TEXTURE_SCALES.any { abs(it - s) < 1e-6 }) { "Texture scale $s not allowed" }
            put(PerfProp.TEXTURE_WIDTH, textureSize(DEFAULT_TEXTURE_WIDTH, s))
            put(PerfProp.TEXTURE_HEIGHT, textureSize(DEFAULT_TEXTURE_HEIGHT, s))
        }
        return out
    }

    companion object {
        val TEXTURE_SCALES = listOf(0.8, 1.0, 1.2, 1.4)
        const val DEFAULT_TEXTURE_WIDTH = 1440
        const val DEFAULT_TEXTURE_HEIGHT = 1584

        /** Rounded to a multiple of 32. */
        fun textureSize(base: Int, scale: Double): Int = (base * scale / 32).roundToInt() * 32
    }
}

/** Props a game launch set on top of the global profile. */
@Serializable
data class GameSessionRecord(val pkg: String, val props: List<String>, val startedAt: String)

@Serializable
data class PerfFile(
    val schema: Int = 1,
    val games: Map<String, PerfProfile> = emptyMap(),
    /** Props a game launch set on top of the global profile and not put back yet (survives a killed Q2I). */
    val session: GameSessionRecord? = null,
    /** What the last "Tune all my games" changed, for its Undo (null = nothing to undo). */
    val tuneUndo: TuneUndo? = null,
)

object PerfCommands {
    fun set(prop: PerfProp, value: Int): String {
        require(value in prop.allowed) { "Value $value not allowed for ${prop.key}" }
        return "setprop ${prop.key} $value"
    }

    fun clear(prop: PerfProp): String = "setprop ${prop.key} \"\""

    fun get(prop: PerfProp): String = "getprop ${prop.key}"
}

/** [wanted] null = cleared. [actual] = what getprop returned afterwards (null when it could not be read). */
data class PropResult(val prop: PerfProp, val wanted: Int?, val actual: String?, val ok: Boolean)

/**
 * Performance props. The global profile lives in applied.json `props` (prop key → value), so the PC restore
 * scripts keep reporting it unchanged; per-game profiles live in perf.json. Props reset when the headset restarts,
 * so the boot receiver replays the global profile.
 */
class PerfEngine(
    private val shell: Shell,
    private val store: StateStore,
    private val health: HealthStore,
    private val clock: Clock,
) {
    /** Props of the game profile currently set on top of the global one (null = none). */
    @Volatile private var gameProps: Set<PerfProp>? = null

    /** The verified global profile from applied.json (unknown keys and invalid values are left out). */
    fun globalProps(): Map<PerfProp, Int> = validated(store.readApplied().props)

    private fun validated(props: Map<String, String>): Map<PerfProp, Int> = props.mapNotNull { (k, v) ->
        val p = PerfProp.byKey(k) ?: return@mapNotNull null
        val value = v.trim().toIntOrNull()?.takeIf { it in p.allowed } ?: return@mapNotNull null
        p to value
    }.toMap()

    /**
     * Sets [profile] as the global profile: clears props Q2I set before that are not in the new profile, sets the
     * new ones, reads each back with getprop, then writes applied.json `props` and logs each prop. Partial failure
     * leaves applied.json matching the device.
     */
    suspend fun applyGlobal(profile: PerfProfile, by: LogBy): List<PropResult> {
        val wanted = profile.props()
        val previous = store.readApplied().props
        val results = mutableListOf<PropResult>()
        for (p in validated(previous).keys - wanted.keys) results += clear(p, by)
        for ((p, v) in wanted) results += set(p, v, by)
        store.updateApplied { a ->
            val props = a.props.toMutableMap()
            for (r in results) {
                when {
                    r.ok && r.wanted != null -> props[r.prop.key] = r.wanted.toString()
                    r.ok -> props.remove(r.prop.key)
                    // Failed: keep what the device now holds if Q2I had set this prop before, else nothing.
                    !r.actual.isNullOrBlank() && r.prop.key in previous -> props[r.prop.key] = r.actual
                    else -> props.remove(r.prop.key)
                }
            }
            a.copy(props = props)
        }
        forgetSession()
        return results
    }

    /** Clears every prop in applied.json `props` and empties the map (props that failed to clear stay listed). */
    suspend fun clearGlobal(by: LogBy): List<PropResult> {
        val props = store.readApplied().props
        val results = mutableListOf<PropResult>()
        val unknown = mutableListOf<String>()
        for (k in props.keys) {
            // Recording quality belongs to CaptureQualityEngine: it stays set and listed.
            if (CaptureProp.isCaptureKey(k)) continue
            val p = PerfProp.byKey(k)
            if (p == null) {
                unknown += k
                log("Skipped unknown setting $k", by, false)
            } else {
                results += clear(p, by)
            }
        }
        val failed = results.filterNot { it.ok }.map { it.prop.key }.toSet()
        store.updateApplied { a -> a.copy(props = a.props.filterKeys { it in failed || CaptureProp.isCaptureKey(it) }) }
        forgetSession()
        return results
    }

    /** Boot: replays applied.json `props` (keys and values re-validated; unknown ones are skipped and logged). */
    suspend fun reapplyAtBoot(): List<PropResult> {
        val props = store.readApplied().props
        val valid = validated(props)
        for (k in props.keys) {
            if (CaptureProp.isCaptureKey(k)) continue
            val p = PerfProp.byKey(k)
            if (p == null || p !in valid) log("Skipped unknown or invalid setting $k", LogBy.boot, false)
        }
        return valid.map { (p, v) -> set(p, v, LogBy.boot) }
    }

    /** Before launching [pkg] from Q2I: the game's profile on top of the global one. Not recorded in applied.json. */
    suspend fun applyForGame(pkg: String): List<PropResult> {
        Commands.requireValid(pkg)
        val game = health.readPerf().games[pkg]?.props().orEmpty()
        if (game.isEmpty()) return emptyList()
        // A previous game's props that were not put back yet stay on the list, so restoreGlobal still undoes them.
        val pending = gameProps ?: health.readPerf().session?.props?.mapNotNull { PerfProp.byKey(it) }?.toSet().orEmpty()
        val touched = pending + game.keys
        // Recorded before the first setprop: a crash half-way still leaves a record of every prop that may have changed.
        health.updatePerf { it.copy(session = GameSessionRecord(pkg, touched.map { p -> p.key }, clock.instant().toString())) }
        gameProps = touched
        val results = game.map { (p, v) -> set(p, v, null) }
        log("Game settings for $pkg: ${results.count { it.ok }} of ${results.size} set", LogBy.user, results.all { it.ok })
        return results
    }

    /**
     * Puts the global profile back (undoes applyForGame). Uses the props of this process's last game launch, or the
     * persisted perf.json `session` when Q2I was killed during a game. The record stays when a prop could not be set,
     * so a later call retries.
     */
    suspend fun restoreGlobal(): List<PropResult> {
        val touched = gameProps
            ?: health.readPerf().session?.props?.mapNotNull { PerfProp.byKey(it) }?.toSet()
            ?: return emptyList()
        val global = globalProps()
        val results = touched.map { p -> global[p]?.let { set(p, it, null) } ?: clear(p, null) }
        if (results.all { it.ok }) forgetSession()
        return results
    }

    /** True when a game's props may still be set on top of the global profile. Reads perf.json: never on main. */
    fun hasPendingRestore(): Boolean = gameProps != null || health.readPerf().session != null

    /** Drops the game-session record without touching props (boot: props are already gone after a restart). */
    fun forgetSession() {
        gameProps = null
        if (health.readPerf().session != null) health.updatePerf { it.copy(session = null) }
    }

    private suspend fun set(p: PerfProp, v: Int, by: LogBy?): PropResult {
        val r = runCatching { shell.run(PerfCommands.set(p, v)) }.onFailure(::rethrowCancellation).getOrNull()
        val actual = read(p)
        val ok = r?.ok == true && actual == v.toString()
        if (by != null) log("${p.key} = $v" + if (ok) "" else " (reads back as ${actual ?: "unknown"})", by, ok)
        return PropResult(p, v, actual, ok)
    }

    private suspend fun clear(p: PerfProp, by: LogBy?): PropResult {
        val r = runCatching { shell.run(PerfCommands.clear(p)) }.onFailure(::rethrowCancellation).getOrNull()
        val actual = read(p)
        val ok = r?.ok == true && actual == ""
        if (by != null) log("${p.key} cleared" + if (ok) "" else " (reads back as ${actual ?: "unknown"})", by, ok)
        return PropResult(p, null, actual, ok)
    }

    private suspend fun read(p: PerfProp): String? {
        val r = runCatching { shell.run(PerfCommands.get(p)) }.onFailure(::rethrowCancellation).getOrNull() ?: return null
        return if (r.exitCode == 0) r.stdout.trim() else null
    }

    private fun log(detail: String, by: LogBy, ok: Boolean) =
        store.log.append(LogEntry(clock.instant().toString(), LogKind.prop, null, detail, by, ok))
}

/** Cancellation must reach the caller; every other failure becomes a result. */
internal fun rethrowCancellation(e: Throwable) {
    if (e is kotlinx.coroutines.CancellationException) throw e
}
