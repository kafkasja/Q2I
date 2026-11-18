package dev.q2i.bridge

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AdbKeysTest {
    private fun tempDir(): File = Files.createTempDirectory("q2i-keys").toFile().apply { deleteOnExit() }

    @Test fun generatesOnceAndLoadsTheSameKey() {
        val dir = tempDir()
        val (key, cert) = AdbKeys(dir).load()
        val (key2, cert2) = AdbKeys(dir).load()
        assertContentEquals(key.encoded, key2.encoded)
        assertEquals(cert, cert2)
        assertTrue(File(dir, "adbkey.pk8").isFile && File(dir, "adbkey.crt").isFile)
    }

    @Test fun damagedKeyIsReportedAndNeverReplaced() {
        val dir = tempDir()
        AdbKeys(dir).load()
        val keyFile = File(dir, "adbkey.pk8")
        keyFile.writeBytes(byteArrayOf(1, 2, 3))
        val e = assertFailsWith<AdbKeyDamagedException> { AdbKeys(dir).load() }
        assertTrue(e.message.orEmpty().contains("damaged"))
        assertContentEquals(byteArrayOf(1, 2, 3), keyFile.readBytes())
    }

    @Test fun missingCertificateIsReportedAndKeyKept() {
        val dir = tempDir()
        AdbKeys(dir).load()
        val key = File(dir, "adbkey.pk8").readBytes()
        File(dir, "adbkey.crt").delete()
        assertFailsWith<AdbKeyDamagedException> { AdbKeys(dir).load() }
        assertContentEquals(key, File(dir, "adbkey.pk8").readBytes())
    }
}
