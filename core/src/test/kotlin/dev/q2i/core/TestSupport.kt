package dev.q2i.core

import java.io.File
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

object TestSupport {
    val catalog: Catalog by lazy {
        Catalog.parse(TestSupport::class.java.getResource("/test-catalog.json")!!.readText())
    }

    val now: Instant = Instant.parse("2026-11-18T12:00:00Z")
    val clock: Clock = Clock.fixed(now, ZoneOffset.UTC)

    /** The test headset's user-installed apps (FLAG_SYSTEM unset). */
    val userApps: (String) -> Boolean = { it == "com.beatgames.beatsaber" }

    fun tempDir(): File = Files.createTempDirectory("q2i-test").toFile().apply { deleteOnExit() }

    fun deviceStates(vararg pkgs: String, bucket: Int = Buckets.RARE) =
        pkgs.associateWith { PackageState(enabled = true, bucket = bucket, runAnyInBackground = "default") }
}
