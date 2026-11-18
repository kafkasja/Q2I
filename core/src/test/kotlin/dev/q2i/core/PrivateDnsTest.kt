package dev.q2i.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

private class FakeSettings(initial: Map<String, String> = emptyMap()) : GlobalSettings {
    val values = initial.toMutableMap()
    var refuse = false
    override suspend fun get(key: String) = values[key]
    override suspend fun put(key: String, value: String): Boolean {
        if (refuse) return false
        values[key] = value
        return true
    }
    override suspend fun delete(key: String): Boolean {
        values.remove(key)
        return true
    }
}

/** Resolves everything, except [blockedWith] hosts while that server is set, and nothing when [offline]. */
private class FakeProbe(val settings: FakeSettings) : DnsProbe {
    var offline = false
    val blockedWith = mutableMapOf<String, Set<String>>()
    override suspend fun resolves(host: String): Boolean {
        if (offline) return false
        val server = settings.values[PrivateDns.SPECIFIER]
        return host !in blockedWith[server].orEmpty()
    }
}

class PrivateDnsTest {
    private fun control(s: FakeSettings, p: FakeProbe = FakeProbe(s), dir: File = TestSupport.tempDir(), mirror: File? = null) =
        PrivateDnsControl(s, p, dir, null, TestSupport.clock, mirror, pause = {})

    @Test
    fun `host validation and normalising`() {
        assertTrue(PrivateDns.isValidHost("dns.adguard-dns.com"))
        assertFalse(PrivateDns.isValidHost("localhost"))
        assertFalse(PrivateDns.isValidHost("1.1.1.1"))
        assertFalse(PrivateDns.isValidHost("a.b;rm -rf"))
        assertFalse(PrivateDns.isValidHost("-x.com"))
        assertEquals("dns.example.com", PrivateDns.normalizeHost("  TLS://DNS.Example.com:853/ "))
        assertEquals("dns.example.com", PrivateDns.normalizeHost("https://dns.example.com/dns-query"))
        assertNull(PrivateDns.normalizeHost("not a host"))
        assertNull(PrivateDns.normalizeHost(""))
    }

    @Test
    fun `block answers are recognised`() {
        assertTrue(PrivateDns.isBlockAnswer(byteArrayOf(0, 0, 0, 0)))
        assertTrue(PrivateDns.isBlockAnswer(byteArrayOf(127, 0, 0, 1)))
        assertTrue(PrivateDns.isBlockAnswer(ByteArray(16)))
        assertTrue(PrivateDns.isBlockAnswer(ByteArray(15) + byteArrayOf(1)))
        assertFalse(PrivateDns.isBlockAnswer(byteArrayOf(57, 145.toByte(), 1, 2)))
    }

    @Test
    fun `commands only take known keys and valid values`() {
        assertEquals("settings put global private_dns_mode hostname", PrivateDns.putCommand(PrivateDns.MODE, "hostname"))
        assertEquals("settings delete global private_dns_specifier", PrivateDns.deleteCommand(PrivateDns.SPECIFIER))
        assertTrue(runCatching { PrivateDns.putCommand(PrivateDns.MODE, "evil") }.isFailure)
        assertTrue(runCatching { PrivateDns.putCommand(PrivateDns.SPECIFIER, "x; reboot") }.isFailure)
        assertTrue(runCatching { PrivateDns.getCommand("adb_enabled") }.isFailure)
    }

    @Test
    fun `switching on records the unset original and Off deletes the settings again`() = runBlocking {
        val s = FakeSettings()
        val mirror = TestSupport.tempDir()
        val c = control(s, mirror = mirror)
        val r = c.apply(DnsChoice.ADS)
        assertEquals(DnsOutcome.ON, r.outcome)
        assertEquals("hostname", s.values[PrivateDns.MODE])
        assertEquals(PrivateDns.ADS_HOST, s.values[PrivateDns.SPECIFIER])
        assertEquals(DnsSetting(null, null), c.read().original)
        assertTrue(File(mirror, PrivateDnsControl.FILE).isFile)

        // A second choice keeps the first original.
        assertEquals(DnsOutcome.ON, c.apply(DnsChoice.FAMILY).outcome)
        assertEquals(DnsSetting(null, null), c.read().original)
        assertEquals(DnsChoice.FAMILY, c.read().choice)

        assertEquals(DnsOutcome.RESTORED, c.apply(DnsChoice.OFF).outcome)
        assertTrue(s.values.isEmpty())
        assertNull(c.read().original)
        assertFalse(c.changed)
    }

    @Test
    fun `an original opportunistic setting comes back exactly`() = runBlocking {
        val s = FakeSettings(mapOf(PrivateDns.MODE to "opportunistic"))
        val c = control(s)
        c.apply(DnsChoice.CUSTOM, "dns.example.com")
        assertEquals("dns.example.com", s.values[PrivateDns.SPECIFIER])
        assertEquals(DnsOutcome.RESTORED, c.restore().outcome)
        assertEquals(mapOf(PrivateDns.MODE to "opportunistic"), s.values)
    }

    @Test
    fun `Meta hosts failing switches back automatically`() = runBlocking {
        val s = FakeSettings()
        val p = FakeProbe(s).apply { blockedWith[PrivateDns.FAMILY_HOST] = setOf("graph.oculus.com") }
        val c = control(s, p)
        val r = c.apply(DnsChoice.FAMILY)
        assertEquals(DnsOutcome.REVERTED, r.outcome)
        assertTrue(s.values.isEmpty())
        assertNull(c.read().original)
    }

    @Test
    fun `reverting from one filter to another keeps the original journal`() = runBlocking {
        val s = FakeSettings()
        val p = FakeProbe(s).apply { blockedWith["bad.example.com"] = PrivateDns.CHECK_HOSTS.toSet() }
        val c = control(s, p)
        c.apply(DnsChoice.ADS)
        assertEquals(DnsOutcome.REVERTED, c.apply(DnsChoice.CUSTOM, "bad.example.com").outcome)
        assertEquals(PrivateDns.ADS_HOST, s.values[PrivateDns.SPECIFIER])
        assertEquals(DnsSetting(null, null), c.read().original)
        assertEquals(DnsChoice.ADS, c.read().choice)
    }

    @Test
    fun `offline refuses to change anything`() = runBlocking {
        val s = FakeSettings()
        val p = FakeProbe(s).apply { offline = true }
        val c = control(s, p)
        assertEquals(DnsOutcome.FAILED, c.apply(DnsChoice.ADS).outcome)
        assertTrue(s.values.isEmpty())
        assertNull(c.read().original)
    }

    @Test
    fun `invalid custom name is refused`() = runBlocking {
        val s = FakeSettings()
        assertEquals(DnsOutcome.FAILED, control(s).apply(DnsChoice.CUSTOM, "nope").outcome)
        assertTrue(s.values.isEmpty())
    }

    @Test
    fun `a refused write puts the old setting back`() = runBlocking {
        val s = FakeSettings().apply { refuse = true }
        val c = control(s)
        assertEquals(DnsOutcome.FAILED, c.apply(DnsChoice.ADS).outcome)
        assertTrue(s.values.isEmpty())
        assertNull(c.read().original)
    }

    @Test
    fun `restore without a change does nothing`() = runBlocking {
        val s = FakeSettings(mapOf(PrivateDns.MODE to "off"))
        assertEquals(DnsOutcome.UNCHANGED, control(s).restore().outcome)
        assertEquals("off", s.values[PrivateDns.MODE])
    }

    @Test
    fun `choice is read from the setting`() {
        assertEquals(DnsChoice.OFF, PrivateDns.choiceOf(DnsSetting()))
        assertEquals(DnsChoice.OFF, PrivateDns.choiceOf(DnsSetting("opportunistic", "dns.adguard-dns.com")))
        assertEquals(DnsChoice.ADS, PrivateDns.choiceOf(DnsSetting("hostname", PrivateDns.ADS_HOST)))
        assertEquals(DnsChoice.CUSTOM, PrivateDns.choiceOf(DnsSetting("hostname", "x.example.com")))
    }
}
