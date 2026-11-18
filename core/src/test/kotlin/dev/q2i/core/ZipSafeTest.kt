package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ZipSafeTest {
    private val dir = "${FilePaths.STAGING_DIR}/1-00000001"

    @Test fun refusesEscapes() {
        listOf("../evil.txt", "a/../../b", "/etc/x", "C:/x", "c:x", "\\x", "..\\x", "a\u0000b").forEach { name ->
            assertFailsWith<UnsafeZipEntry>(name) { ZipSafe.target(dir, name) }
        }
        assertFailsWith<UnsafeZipEntry> { ZipSafe.target(dir, "./") }
        assertFailsWith<UnsafeZipEntry> { ZipSafe.target(dir, "a/..") }
    }

    @Test fun normalisesSafeNames() {
        assertEquals("$dir/a/b.txt", ZipSafe.target(dir, "a\\b.txt"))
        assertEquals("$dir/b", ZipSafe.target(dir, "a/../b"))
        assertEquals("$dir/Mods/x.dll", ZipSafe.target(dir, "./Mods//x.dll"))
        assertEquals("$dir/Mods", ZipSafe.target(dir, "Mods/"))
        assertEquals(listOf("a", "b"), ZipSafe.segments("a/./b/"))
    }

    @Test fun zipBombLimit() {
        assertTrue(ZipSafe.fits(listOf(100, 200), 1_000_000_000))
        assertFalse(ZipSafe.fits(listOf(600_000_000), 1_000_000_000))
        assertFalse(ZipSafe.fits(List(ZipSafe.MAX_ENTRIES + 1) { 0L }, Long.MAX_VALUE))
    }

    @Test fun fitsCannotOverflow() {
        assertFalse(ZipSafe.fits(listOf(Long.MAX_VALUE, Long.MAX_VALUE, 10), 1_000_000_000))
        assertFalse(ZipSafe.fits(listOf(Long.MAX_VALUE - 5, 10), Long.MAX_VALUE))
        assertFalse(ZipSafe.fits(listOf(-1, -1), 1_000_000_000, unknownAs = Long.MAX_VALUE))
        assertTrue(ZipSafe.fits(listOf(-1), 1_000_000_000, unknownAs = Long.MIN_VALUE), "a negative stand-in counts as 0")
        assertFalse(ZipSafe.fits(emptyList(), 100), "less than the reserve free")
    }
}
