package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GamePresetsTest {
    private fun app(pkg: String, label: String, kind: AppKind = AppKind.VR, source: AppSource = AppSource.STORE) =
        LibraryApp(pkg, label, kind, source)

    private val beat = app("com.beatgames.beatsaber", "Beat Saber")
    private val vail = app("com.AEXLAB.VAIL", "VAIL")
    private val blade = app("com.WarpFrog.BladeAndSorcery", "Blade & Sorcery", source = AppSource.SIDELOADED)
    private val worlds = app("com.facebook.horizon", "Horizon Worlds", source = AppSource.META)
    private val panel = app("quest.side.vr", "SideQuest", AppKind.PANEL, AppSource.SIDELOADED)
    private val apps = listOf(vail, beat, blade, worlds, panel)
    private val custom = PerfProfile(refreshRate = 120, gpuLevel = 4)

    @Test fun presetValuesAreSafeForQuest2() {
        for (p in GamePreset.entries) {
            val profile = p.profile ?: continue
            val props = profile.props() // validates every value
            props[PerfProp.CPU_LEVEL]?.let { assertTrue(it in 0..4) }
            props[PerfProp.GPU_LEVEL]?.let { assertTrue(it in 0..4) }
            props[PerfProp.FOVEATION_LEVEL]?.let { assertTrue(it in 0..3) }
            props[PerfProp.REFRESH_RATE]?.let { assertTrue(it in setOf(72, 80, 90)) }
            profile.textureScale?.let { assertTrue(it <= 1.35) }
            assertTrue(p.summary.isNotBlank())
        }
        assertEquals(90, GamePreset.SMOOTH.profile!!.refreshRate)
        assertEquals(72, GamePreset.LONG_BATTERY.profile!!.refreshRate)
    }

    @Test fun presetsAreDistinct() {
        val profiles = GamePreset.entries.mapNotNull { it.profile }
        assertEquals(profiles.size, profiles.toSet().size)
        assertTrue(PerfProfile() !in profiles)
    }

    @Test fun recognisesSavedProfiles() {
        assertEquals(GamePreset.DEFAULT, GamePreset.of(null))
        assertEquals(GamePreset.DEFAULT, GamePreset.of(PerfProfile()))
        assertEquals(GamePreset.CUSTOM, GamePreset.of(custom))
        for (p in GamePreset.entries) p.profile?.let { assertEquals(p, GamePreset.of(it)) }
    }

    @Test fun presetSurvivesPerfJsonAndOldFilesStillLoad() {
        val dir = TestSupport.tempDir()
        val health = HealthStore(dir)
        // A perf.json written before presets existed.
        java.io.File(dir, "perf.json").writeText("""{"schema":1,"games":{"com.AEXLAB.VAIL":{"refreshRate":120,"gpuLevel":4}}}""")
        assertEquals(custom, health.readPerf().games["com.AEXLAB.VAIL"])
        assertNull(health.readPerf().tuneUndo)
        health.updatePerf { it.copy(games = it.games + ("com.beatgames.beatsaber" to GamePreset.SHARP.profile!!)) }
        val back = HealthStore(dir).readPerf().games
        assertEquals(GamePreset.SHARP, GamePreset.of(back["com.beatgames.beatsaber"]))
        assertEquals(GamePreset.CUSTOM, GamePreset.of(back["com.AEXLAB.VAIL"]))
    }

    @Test fun planCoversVrGamesOnlyAndKeepsCustom() {
        val plan = GameTuning.plan(apps, mapOf(vail.pkg to custom, blade.pkg to GamePreset.SHARP.profile!!), TuneLean.SMOOTH)
        assertEquals(listOf("Beat Saber", "Blade & Sorcery", "VAIL"), plan.map { it.label })
        assertEquals(GamePreset.SMOOTH, plan.first { it.pkg == beat.pkg }.chosen)
        assertEquals(GamePreset.SHARP, plan.first { it.pkg == blade.pkg }.current)
        assertEquals(GamePreset.SMOOTH, plan.first { it.pkg == blade.pkg }.chosen)
        assertEquals(GamePreset.CUSTOM, plan.first { it.pkg == vail.pkg }.chosen)
        assertEquals(GamePreset.BALANCED, GameTuning.plan(apps, emptyMap(), TuneLean.BALANCED).first().chosen)
    }

    @Test fun applyThenUndoRestoresPreviousSettings() {
        val games = mapOf(vail.pkg to custom, blade.pkg to GamePreset.SHARP.profile!!)
        val items = GameTuning.plan(apps, games, TuneLean.BATTERY)
            .map { if (it.pkg == blade.pkg) it.copy(chosen = GamePreset.DEFAULT) else it }
        val r = GameTuning.apply(games, items, "2026-11-18T12:00:00Z")
        assertEquals(2, r.changed)
        assertEquals(GamePreset.LONG_BATTERY.profile, r.games[beat.pkg])
        assertNull(r.games[blade.pkg])
        assertEquals(custom, r.games[vail.pkg])
        val undo = assertNotNull(r.undo)
        val back = GameTuning.undo(r.games, undo)
        assertEquals(games, back.games)
        assertEquals(2, back.restored)
    }

    @Test fun undoKeepsLaterManualChanges() {
        val r = GameTuning.apply(emptyMap(), GameTuning.plan(apps, emptyMap(), TuneLean.BALANCED), "t")
        val edited = r.games + (beat.pkg to custom)
        val back = GameTuning.undo(edited, r.undo!!)
        assertEquals(custom, back.games[beat.pkg])
        assertNull(back.games[vail.pkg])
        assertEquals(1, back.keptChanged)
        assertEquals(2, back.restored)
    }

    @Test fun nothingToChangeMeansNoUndo() {
        val games = mapOf(beat.pkg to GamePreset.BALANCED.profile!!)
        val items = listOf(TuneItem(beat.pkg, "Beat Saber", GamePreset.BALANCED, GamePreset.BALANCED))
        val r = GameTuning.apply(games, items, "t")
        assertEquals(0, r.changed)
        assertNull(r.undo)
    }

    @Test fun rejectsBadPackageNames() {
        assertFailsWith<IllegalArgumentException> {
            GameTuning.apply(emptyMap(), listOf(TuneItem("bad; rm -rf /", "x", GamePreset.DEFAULT, GamePreset.SMOOTH)), "t")
        }
    }
}
