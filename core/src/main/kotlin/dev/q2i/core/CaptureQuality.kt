package dev.q2i.core

import java.time.Clock

/**
 * Meta's documented capture properties (https://developers.meta.com/horizon/documentation/native/android/ts-systemproperties/).
 * Only the values in [allowed] can ever be set. Full frame rate goes by two names in Meta's docs and community tools
 * (`capture.fullRate` and `fullRateCapture`), so Q2I sets both; an unused debug property has no effect.
 */
enum class CaptureProp(val key: String, val allowed: Set<Int>) {
    WIDTH("debug.oculus.capture.width", setOf(1024, 1280, 1920)),
    HEIGHT("debug.oculus.capture.height", setOf(720, 1024, 1080)),
    BITRATE("debug.oculus.capture.bitrate", setOf(3_000_000, 5_000_000, 10_000_000, 20_000_000)),
    FULL_RATE("debug.oculus.capture.fullRate", setOf(1)),
    FULL_RATE_CAPTURE("debug.oculus.fullRateCapture", setOf(1));

    companion object {
        fun byKey(key: String): CaptureProp? = entries.firstOrNull { it.key == key }
        fun isCaptureKey(key: String): Boolean = byKey(key) != null
    }
}

/** A recording quality. [DEFAULT] sets nothing: Meta's own choice. Values are bits per second and pixels. */
enum class CapturePreset(val title: String, val summary: String, val props: Map<CaptureProp, Int>) {
    DEFAULT("Default (Meta)", "Meta's own quality. Q2I sets nothing.", emptyMap()),
    SHARP(
        "Sharp",
        "Wide 1920 x 1080 at 20 Mbit/s. Best for YouTube; about 150 MB per minute.",
        mapOf(CaptureProp.WIDTH to 1920, CaptureProp.HEIGHT to 1080, CaptureProp.BITRATE to 20_000_000),
    ),
    SMALL(
        "Small files",
        "Meta's picture size at 3 Mbit/s. Good for sending to friends; about 23 MB per minute.",
        mapOf(CaptureProp.BITRATE to 3_000_000),
    ),
    SMOOTH(
        "Smooth motion",
        "Records every frame the headset shows instead of every second one, at 10 Mbit/s; about 75 MB per minute.",
        mapOf(CaptureProp.FULL_RATE to 1, CaptureProp.FULL_RATE_CAPTURE to 1, CaptureProp.BITRATE to 10_000_000),
    );

    init {
        props.forEach { (p, v) -> require(v in p.allowed) { "Value $v not allowed for ${p.key}" } }
    }

    companion object {
        /** The preset whose props are exactly [props] (capture keys only), or null for a mix no preset matches. */
        fun matching(props: Map<String, String>): CapturePreset? {
            val capture = props.filterKeys(CaptureProp::isCaptureKey)
            return entries.firstOrNull { p -> p.props.map { (k, v) -> k.key to v.toString() }.toMap() == capture }
        }
    }
}

data class CaptureResult(val prop: CaptureProp, val wanted: Int?, val actual: String?, val ok: Boolean)

/**
 * Recording quality. What Q2I set lives in applied.json `props` next to the performance props, so the PC restore
 * scripts list it and "Undo everything" clears it; props reset at every restart, so the boot check sets them again.
 * PerfEngine leaves these keys alone.
 */
class CaptureQualityEngine(private val shell: Shell, private val store: StateStore, private val clock: Clock) {

    /** The current preset from applied.json; null when the recorded values match no preset. */
    fun current(): CapturePreset? = CapturePreset.matching(store.readApplied().props)

    /**
     * Sets [preset]: clears capture props Q2I set before that the preset doesn't use, sets the rest and reads each back.
     * applied.json then matches the device: a prop that failed to clear stays listed.
     */
    suspend fun apply(preset: CapturePreset, by: LogBy): List<CaptureResult> {
        val previous = store.readApplied().props.filterKeys(CaptureProp::isCaptureKey)
        val results = mutableListOf<CaptureResult>()
        for (k in previous.keys) {
            val p = CaptureProp.byKey(k) ?: continue
            if (p !in preset.props) results += clear(p, by)
        }
        for ((p, v) in preset.props) results += set(p, v, by)
        record(results, previous)
        log("Recording quality: ${preset.title} (${results.count { it.ok }} of ${results.size} set)", by, results.all { it.ok })
        return results
    }

    /** Undo everything: back to Meta's own quality. Nothing to do when Q2I set nothing. */
    suspend fun reset(by: LogBy): List<CaptureResult> =
        if (store.readApplied().props.keys.none(CaptureProp::isCaptureKey)) emptyList() else apply(CapturePreset.DEFAULT, by)

    /** Boot: sets the recorded capture props again (re-validated; anything unknown or invalid is skipped). */
    suspend fun reapplyAtBoot(): List<CaptureResult> {
        val out = mutableListOf<CaptureResult>()
        for ((k, v) in store.readApplied().props) {
            val p = CaptureProp.byKey(k) ?: continue
            val value = v.trim().toIntOrNull()?.takeIf { it in p.allowed }
            if (value == null) {
                log("Skipped invalid recording setting $k", LogBy.boot, false)
                continue
            }
            out += set(p, value, LogBy.boot)
        }
        return out
    }

    private fun record(results: List<CaptureResult>, previous: Map<String, String>) {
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
    }

    private suspend fun set(p: CaptureProp, v: Int, by: LogBy): CaptureResult {
        require(v in p.allowed) { "Value $v not allowed for ${p.key}" }
        val r = runCatching { shell.run("setprop ${p.key} $v") }.onFailure(::rethrowCancellation).getOrNull()
        val actual = read(p)
        val ok = r?.ok == true && actual == v.toString()
        if (!ok) log("${p.key} = $v (reads back as ${actual ?: "unknown"})", by, false)
        return CaptureResult(p, v, actual, ok)
    }

    private suspend fun clear(p: CaptureProp, by: LogBy): CaptureResult {
        val r = runCatching { shell.run("setprop ${p.key} \"\"") }.onFailure(::rethrowCancellation).getOrNull()
        val actual = read(p)
        val ok = r?.ok == true && actual == ""
        if (!ok) log("${p.key} cleared (reads back as ${actual ?: "unknown"})", by, false)
        return CaptureResult(p, null, actual, ok)
    }

    private suspend fun read(p: CaptureProp): String? {
        val r = runCatching { shell.run("getprop ${p.key}") }.onFailure(::rethrowCancellation).getOrNull() ?: return null
        return if (r.exitCode == 0) r.stdout.trim() else null
    }

    private fun log(detail: String, by: LogBy, ok: Boolean) =
        store.log.append(LogEntry(clock.instant().toString(), LogKind.prop, null, detail, by, ok))
}
