package dev.q2i.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HealthStoreTest {
    private val example = """
        {
          "schema": 1,
          "records": [
            { "id": "auto_sleep", "status": "done", "appliedAt": "2026-11-20T09:12:00Z",
              "settingBefore": "14400000", "settingAfter": "300000",
              "before": { "idlePctPerHour": 0.48, "idleHours": 31.5,
                          "checkin": { "batteryRealtimeMs": 91990423, "dischargeMah": 1008, "deepDozeMah": 258, "deepIdleMs": 88469709, "uids": {} } } },
            { "id": "doze_allowlist_ocms", "status": "applied", "appliedAt": "2026-11-21T18:00:00Z", "packages": ["com.oculus.ocms"] },
            { "id": "some_future_id", "status": "applied", "appliedAt": "2026-11-21T18:00:00Z", "newField": 1 }
          ]
        }
    """.trimIndent()

    @Test fun roundTripOfExample() {
        val dir = TestSupport.tempDir()
        File(dir, "optimizations.json").writeText(example)
        val store = HealthStore(dir)
        val file = store.readOptimizations()
        assertEquals(2, file.records.size) // the record with an unknown id is skipped
        val auto = assertNotNull(file.current(OptId.AUTO_SLEEP))
        assertEquals(RecordStatus.DONE, auto.status)
        assertEquals("300000", auto.settingAfter)
        assertEquals(258, auto.before?.checkin?.deepDozeMah)
        assertEquals(listOf("com.oculus.ocms"), file.current(OptId.DOZE_ALLOWLIST_OCMS)?.packages)

        store.updateOptimizations { it }
        assertEquals(file, store.readOptimizations())
        assertTrue(File(dir, "optimizations.json").readText().contains("\"doze_allowlist_ocms\""))
    }

    @Test fun unreadableFileIsKeptAsBad() {
        val dir = TestSupport.tempDir()
        val f = File(dir, "optimizations.json")
        val broken = "{ \"schema\": 1, \"records\": [ { \"id\": "
        f.writeText(broken)
        val store = HealthStore(dir)
        assertTrue(store.readOptimizations().records.isEmpty())
        assertEquals(broken, File(dir, "optimizations.json.bad").readText())
        store.append(OptimizationRecord(OptId.CLEAR_CACHES, RecordStatus.DONE, "2026-11-18T12:00:00Z", freedBytes = 5))
        assertEquals(1, store.readOptimizations().records.size)
        assertTrue(File(dir, "optimizations.json.bad").isFile)
    }

    @Test fun perfFile() {
        val store = HealthStore(TestSupport.tempDir())
        assertTrue(store.readPerf().games.isEmpty())
        store.updatePerf { it.copy(games = mapOf("com.a.b" to PerfProfile(refreshRate = 90))) }
        assertEquals(90, store.readPerf().games["com.a.b"]?.refreshRate)
    }
}
