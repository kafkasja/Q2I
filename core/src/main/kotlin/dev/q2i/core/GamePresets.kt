package dev.q2i.core

import kotlinx.serialization.Serializable

/**
 * One-tap game settings. A preset is stored in perf.json as its plain values (a normal [PerfProfile]), so older Q2I
 * versions, the launch path and the restore scripts see nothing new; the preset is recognised again from the values.
 * [DEFAULT] = no game settings (Meta's own), [CUSTOM] = values that match no preset.
 *
 * Values are curated for Quest 2: CPU/GPU levels stay within the stock 0-4 range, foveation within 0-3, the eye
 * texture at most 1.2x (memory), refresh rates are ones Quest 2 supports.
 */
enum class GamePreset(val title: String, val summary: String, val profile: PerfProfile?) {
    DEFAULT("Default", "Meta's own settings for this game. Nothing is changed.", null),
    BALANCED(
        "Balanced",
        "Close to Meta's settings; only softens the edges of the view when the game gets busy, so it stutters less.",
        PerfProfile(foveationDynamic = true),
    ),
    SMOOTH(
        "Smooth",
        "Smoother motion at 90 Hz, with slightly softer edges; uses more battery and runs warmer.",
        PerfProfile(refreshRate = 90, foveationLevel = 2, foveationDynamic = true),
    ),
    SHARP(
        "Sharp",
        "Sharper picture (1.2x detail) with softer edges to keep it smooth; uses more battery and runs warmer.",
        PerfProfile(textureScale = 1.2, foveationLevel = 2, foveationDynamic = true),
    ),
    LONG_BATTERY(
        "Long battery",
        "Plays longer on a charge and stays cooler; motion is less smooth and the edges of the view are softer.",
        PerfProfile(refreshRate = 72, cpuLevel = 2, gpuLevel = 2, foveationLevel = 3, foveationDynamic = true),
    ),
    CUSTOM("Custom", "Your own choice of refresh rate, detail and levels.", null);

    /** The presets a user can pick with one tap (Custom is reached through the detailed controls). */
    val pickable: Boolean get() = this != CUSTOM

    companion object {
        val ONE_TAP = entries.filter { it.pickable }

        /** Which preset a saved game profile is. null or empty = [DEFAULT]; values that match no preset = [CUSTOM]. */
        fun of(profile: PerfProfile?): GamePreset {
            if (profile == null || profile == PerfProfile()) return DEFAULT
            return entries.firstOrNull { it.profile == profile } ?: CUSTOM
        }
    }
}

/** The "Tune all my games" starting point. */
enum class TuneLean(val title: String, val preset: GamePreset) {
    BALANCED("Balanced", GamePreset.BALANCED),
    SMOOTH("Prefer smooth", GamePreset.SMOOTH),
    BATTERY("Prefer battery", GamePreset.LONG_BATTERY),
}

/** One game in the "Tune all my games" preview. [current] is what it has now, [chosen] what it will get. */
data class TuneItem(val pkg: String, val label: String, val current: GamePreset, val chosen: GamePreset)

/**
 * What the last "Tune all my games" changed, for Undo. [before] holds each changed game's previous profile (null =
 * none), [after] what the tune-up saved (null = removed). Undo only puts a game back while it still has [after], so
 * a change made later by hand wins.
 */
@Serializable
data class TuneUndo(
    val at: String,
    val before: Map<String, PerfProfile?> = emptyMap(),
    val after: Map<String, PerfProfile?> = emptyMap(),
)

data class TuneResult(val games: Map<String, PerfProfile>, val undo: TuneUndo?, val changed: Int)

data class UndoResult(val games: Map<String, PerfProfile>, val restored: Int, val keptChanged: Int)

object GameTuning {
    /** Games that can take game settings: VR apps that are not Meta's own. */
    fun tunable(apps: List<LibraryApp>): List<LibraryApp> =
        apps.filter { it.kind == AppKind.VR && it.source != AppSource.META }.sortedBy { it.label.lowercase() }

    /**
     * The preview. Every game gets [lean]'s preset, except games with custom values, which keep them (the user set
     * those by hand); the user can change any line before confirming.
     */
    fun plan(apps: List<LibraryApp>, games: Map<String, PerfProfile>, lean: TuneLean): List<TuneItem> =
        tunable(apps).map { a ->
            val current = GamePreset.of(games[a.pkg])
            TuneItem(a.pkg, a.label, current, if (current == GamePreset.CUSTOM) GamePreset.CUSTOM else lean.preset)
        }

    /**
     * Applies [items] to [games]. [GamePreset.CUSTOM] keeps the game's current values; [GamePreset.DEFAULT] removes
     * its settings. Games not in [items] are left alone. Every value is validated before anything is returned.
     */
    fun apply(games: Map<String, PerfProfile>, items: List<TuneItem>, at: String): TuneResult {
        val next = games.toMutableMap()
        val before = linkedMapOf<String, PerfProfile?>()
        val after = linkedMapOf<String, PerfProfile?>()
        for (item in items) {
            Commands.requireValid(item.pkg)
            if (item.chosen == GamePreset.CUSTOM) continue
            val old = games[item.pkg]
            val new = item.chosen.profile?.also { it.props() }
            if (old == new) continue
            before[item.pkg] = old
            after[item.pkg] = new
            if (new == null) next.remove(item.pkg) else next[item.pkg] = new
        }
        val undo = if (before.isEmpty()) null else TuneUndo(at, before, after)
        return TuneResult(next, undo, before.size)
    }

    /** Puts back what [undo] changed, except games whose settings were changed again since. */
    fun undo(games: Map<String, PerfProfile>, undo: TuneUndo): UndoResult {
        val next = games.toMutableMap()
        var restored = 0
        var kept = 0
        for ((pkg, old) in undo.before) {
            if (games[pkg] != undo.after[pkg]) {
                kept++
                continue
            }
            if (old == null) next.remove(pkg) else next[pkg] = old
            restored++
        }
        return UndoResult(next, restored, kept)
    }
}
