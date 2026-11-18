package dev.q2i.core

import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CapturesTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val r = FilePaths.ROOT
    private fun e(path: String, mtime: Long = 1_700_000_000) = FileEntry(path, false, 100, mtime)

    @Test fun parsesMetaNames() {
        val c = Captures.parse(e("$r/Oculus/Screenshots/com.AnotherAxiom.GorillaTag-20211027-132741.jpg"), zone)!!
        assertEquals("com.AnotherAxiom.GorillaTag", c.pkg)
        assertEquals(LocalDateTime.of(2021, 10, 27, 13, 27, 41).atZone(zone).toEpochSecond(), c.takenEpochS)
        assertEquals(false, c.video)
        val v = Captures.parse(e("$r/Oculus/VideoShots/VirtualDesktop.Android-20230909-111807.mp4"), zone)!!
        assertEquals("VirtualDesktop.Android", v.pkg)
        assertTrue(v.video)
    }

    @Test fun vrchatFoldersAndFallbacks() {
        val c = Captures.parse(e("$r/Pictures/VRChat/2022-01/foo.jpg", 1_641_000_000), zone)!!
        assertEquals(Captures.VRCHAT, c.pkg)
        assertEquals(1_641_000_000, c.takenEpochS)
        val bad = Captures.parse(e("$r/Oculus/Screenshots/x-20211399-999999.jpg", 5), zone)!!
        assertEquals(5, bad.takenEpochS)
        assertNull(Captures.parse(e("$r/Oculus/Screenshots/notes.txt"), zone))
        assertNull(Captures.parse(FileEntry("$r/Oculus/Screenshots/a.jpg", true, 0, 0), zone))
        assertNull(Captures.parse(e("$r/Oculus/Screenshots/bad name-20211027-132741.jpg"), zone)?.pkg)
    }

    @Test fun groupsByMonthNewestFirst() {
        val list = listOf(
            "com.a.b-20211027-132741.jpg", "com.a.b-20211103-100000.jpg", "com.c.d-20211001-100000.mp4", "com.c.d-20211002-100000.mp4",
            "com.c.d-20211003-100000.mp4",
        ).mapNotNull { Captures.parse(e("$r/Oculus/Screenshots/$it"), zone) }
        val months = Captures.byMonth(list, zone)
        assertEquals(listOf(YearMonth.of(2021, 11), YearMonth.of(2021, 10)), months.map { it.first })
        assertEquals("com.c.d-20211003-100000.mp4", months[1].second[1].entry.name)
        assertEquals(listOf("com.c.d" to 3, "com.a.b" to 2), Captures.topApps(list, 6))
    }
}
