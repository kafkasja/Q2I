package dev.q2i.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.io.File
import java.time.Clock

/** The filter choices in Settings > Internet. */
enum class DnsChoice(val title: String) {
    /** Whatever the headset had before Q2I changed it (on a stock headset: automatic). */
    OFF("Off"),
    ADS("Block ads and trackers"),
    FAMILY("Family filter"),
    CUSTOM("Custom"),
}

/**
 * Android's Private DNS settings, as `settings get global` prints them: null means not set (automatic, the
 * stock state). [mode] is off / opportunistic / hostname; [specifier] the DNS-over-TLS server name.
 */
@Serializable
data class DnsSetting(val mode: String? = null, val specifier: String? = null)

/**
 * dns.json. [original] is written once, before Q2I first changes Private DNS, and cleared when it is put back:
 * while it is set, Q2I has changed something. [set] is what Q2I set last.
 */
@Serializable
data class DnsConfig(
    val schema: Int = 1,
    val original: DnsSetting? = null,
    val set: DnsSetting? = null,
    val choice: DnsChoice? = null,
    val setAt: String? = null,
)

/** Reads and writes Settings.Global (in the app: its own permission first, the shell as a fallback). */
interface GlobalSettings {
    suspend fun get(key: String): String?

    /** False when it couldn't be written. */
    suspend fun put(key: String, value: String): Boolean

    /** Removes the setting (back to "not set"). False when it couldn't be removed. */
    suspend fun delete(key: String): Boolean
}

/** Looks names up with the current DNS settings, bypassing any cache. */
interface DnsProbe {
    /** True when [host] resolved to a usable address (not a block answer, see [PrivateDns.isBlockAnswer]), false otherwise. */
    suspend fun resolves(host: String): Boolean
}

object PrivateDns {
    const val MODE = "private_dns_mode"
    const val SPECIFIER = "private_dns_specifier"
    const val MODE_HOSTNAME = "hostname"
    val MODES = setOf("off", "opportunistic", MODE_HOSTNAME)

    /** AdGuard DNS, default servers: ads and trackers blocked. */
    const val ADS_HOST = "dns.adguard-dns.com"

    /** AdGuard DNS, family servers: ads, trackers and adult sites blocked, safe search forced. */
    const val FAMILY_HOST = "family.adguard-dns.com"

    /** Meta's servers that login, the Store and multiplayer need; checked after every change. */
    val CHECK_HOSTS = listOf("graph.oculus.com", "graph.facebook.com", "scontent.oculuscdn.com", "securecdn.oculus.com", "auth.meta.com")

    /** Addresses filters answer with for a blocked name: 0.0.0.0, 127.x.x.x, :: and ::1. Such an answer counts as not resolved. */
    fun isBlockAnswer(address: ByteArray): Boolean = when (address.size) {
        4 -> address.all { it == 0.toByte() } || address[0] == 127.toByte()
        16 -> address.dropLast(1).all { it == 0.toByte() } && (address.last() == 0.toByte() || address.last() == 1.toByte())
        else -> true
    }

    private val label = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")

    /** A DNS server name: letters, digits and hyphens in dot-separated labels, at least two labels, a letter TLD. */
    fun isValidHost(host: String): Boolean {
        if (host.length !in 4..253) return false
        val parts = host.split('.')
        if (parts.size < 2 || !parts.all { label.matches(it) }) return false
        return parts.last().length >= 2 && parts.last().all { it in 'a'..'z' }
    }

    /**
     * What a user typed, as a server name: trimmed, lower case, without "tls://", "https://", a path, a port or a
     * trailing dot. Null when it isn't a valid name (an IP address isn't: Android needs a name here).
     */
    fun normalizeHost(input: String): String? {
        var h = input.trim().lowercase()
        h = h.removePrefix("tls://").removePrefix("https://").removePrefix("dns://")
        h = h.substringBefore('/').substringBefore(':').trimEnd('.')
        return h.takeIf(::isValidHost)
    }

    fun hostFor(choice: DnsChoice, custom: String?): String? = when (choice) {
        DnsChoice.ADS -> ADS_HOST
        DnsChoice.FAMILY -> FAMILY_HOST
        DnsChoice.CUSTOM -> custom?.let(::normalizeHost)
        DnsChoice.OFF -> null
    }

    /** Which choice [s] looks like (CUSTOM for any other server name; OFF for everything that isn't a server name). */
    fun choiceOf(s: DnsSetting): DnsChoice = when {
        s.mode != MODE_HOSTNAME || s.specifier.isNullOrBlank() -> DnsChoice.OFF
        s.specifier == ADS_HOST -> DnsChoice.ADS
        s.specifier == FAMILY_HOST -> DnsChoice.FAMILY
        else -> DnsChoice.CUSTOM
    }

    /** `settings get` prints "null" for a missing setting. */
    fun parseValue(raw: String?): String? = raw?.trim()?.lineSequence()?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    /** Values from dns.json reach a command only through these checks. */
    fun isValidSetting(s: DnsSetting): Boolean =
        (s.mode == null || s.mode in MODES) && (s.specifier == null || isValidHost(s.specifier))

    fun getCommand(key: String) = "settings get global ${requireKey(key)}"
    fun putCommand(key: String, value: String): String {
        require(if (key == MODE) value in MODES else isValidHost(value)) { "Invalid value for $key" }
        return "settings put global ${requireKey(key)} $value"
    }
    fun deleteCommand(key: String) = "settings delete global ${requireKey(key)}"

    private fun requireKey(key: String) = key.also { require(it == MODE || it == SPECIFIER) { "Not a Private DNS setting: $it" } }
}

enum class DnsOutcome {
    /** The new setting is on and Meta's servers answer. */
    ON,

    /** Back to the original setting. */
    RESTORED,

    /** Nothing changed (already so, or nothing to put back). */
    UNCHANGED,

    /** Switched, but Meta's servers didn't answer: Q2I put the previous setting back. */
    REVERTED,

    /** Not done; [DnsResult.message] says why. */
    FAILED,
}

data class DnsResult(val outcome: DnsOutcome, val message: String, val choice: DnsChoice? = null)

/**
 * Private DNS filters (Settings > Internet): an ad-blocking or family DNS-over-TLS server for the whole headset.
 * The original setting is journalled in dns.json before the first change (and mirrored for the PC restore script),
 * so Off, Undo everything and the PC script put back exactly what was there, including "not set". After each switch
 * Meta's servers are looked up; when they stop resolving, the previous setting goes back automatically.
 */
class PrivateDnsControl(
    private val settings: GlobalSettings,
    private val probe: DnsProbe,
    private val dir: File,
    private val log: ActionLog?,
    private val clock: Clock,
    private val mirrorDir: File? = null,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    private val file = File(dir, FILE)
    private val lock = Mutex()

    fun read(): DnsConfig = parseFile(file, DnsConfig.serializer()) ?: DnsConfig()

    /** Q2I changed Private DNS and hasn't put it back yet. */
    val changed: Boolean get() = read().original != null

    suspend fun current(): DnsSetting =
        DnsSetting(PrivateDns.parseValue(settings.get(PrivateDns.MODE)), PrivateDns.parseValue(settings.get(PrivateDns.SPECIFIER)))

    /** Switches to [choice] ([custom] is the server name for CUSTOM). OFF puts back the original. */
    suspend fun apply(choice: DnsChoice, custom: String? = null): DnsResult = guard {
        if (choice == DnsChoice.OFF) return@guard restoreLocked("Turned off the DNS filter")
        val host = PrivateDns.hostFor(choice, custom)
            ?: return@guard DnsResult(DnsOutcome.FAILED, "That isn't a valid server name, such as dns.example.com")
        val before = current()
        val want = DnsSetting(PrivateDns.MODE_HOSTNAME, host)
        if (before == want && read().original != null) return@guard DnsResult(DnsOutcome.UNCHANGED, "${choice.title} is already on", choice)

        // Without working lookups now, Q2I can't tell whether the new server works.
        val baseline = PrivateDns.CHECK_HOSTS.filter { probe.resolves(it) }
        if (baseline.isEmpty()) {
            return@guard DnsResult(DnsOutcome.FAILED, "Connect to Wi-Fi first, so Q2I can check that the filter works")
        }
        val cfg = read()
        if (cfg.original == null) save(cfg.copy(original = before))
        if (!setDns(want)) {
            setDns(before)
            finish(before)
            return@guard DnsResult(DnsOutcome.FAILED, "The headset didn't accept the setting")
        }
        save(read().copy(set = want, choice = choice, setAt = clock.instant().toString()))
        log("Private DNS: ${choice.title} ($host)", true)
        if (worksWith(baseline)) return@guard DnsResult(DnsOutcome.ON, "${choice.title} is on", choice)

        // Meta's servers stopped answering: put back what was there a moment ago.
        setDns(before)
        finish(before)
        log("Private DNS: Meta's servers didn't answer with $host, so the previous setting is back", false)
        DnsResult(
            DnsOutcome.REVERTED,
            "With $host the headset couldn't reach Meta's servers, so Q2I switched it back. Nothing changed.",
            PrivateDns.choiceOf(before),
        )
    }

    /** Puts back the setting from before Q2I's first change (Undo everything). */
    suspend fun restore(): DnsResult = guard { restoreLocked("Private DNS is back to how it was") }

    private suspend fun restoreLocked(okText: String): DnsResult {
        val cfg = read()
        val original = cfg.original ?: return DnsResult(DnsOutcome.UNCHANGED, "Q2I hasn't changed Private DNS", DnsChoice.OFF)
        if (!PrivateDns.isValidSetting(original)) {
            save(DnsConfig())
            return DnsResult(DnsOutcome.FAILED, "dns.json held an unknown setting, so Q2I left Private DNS as it is")
        }
        if (!setDns(original)) return DnsResult(DnsOutcome.FAILED, "The headset didn't accept the setting")
        save(DnsConfig())
        log("Private DNS: back to ${describe(original)}", true)
        return DnsResult(DnsOutcome.RESTORED, okText, PrivateDns.choiceOf(original))
    }

    /** After switching back to [s]: the journal is cleared when [s] is the original. */
    private fun finish(s: DnsSetting) {
        val cfg = read()
        if (cfg.original == s) save(DnsConfig()) else save(cfg.copy(set = s, choice = PrivateDns.choiceOf(s)))
    }

    /** Waits for the new server (Android checks it first), then every host in [hosts] must resolve. */
    private suspend fun worksWith(hosts: List<String>): Boolean {
        repeat(CHECK_TRIES) { i ->
            pause(if (i == 0) FIRST_WAIT_MS else RETRY_WAIT_MS)
            if (hosts.all { probe.resolves(it) }) return true
        }
        return false
    }

    /** Mode last when switching on (the server name must be there first), and specifier deleted when it was unset. */
    private suspend fun setDns(s: DnsSetting): Boolean {
        val okSpec = if (s.specifier == null) settings.delete(PrivateDns.SPECIFIER) else settings.put(PrivateDns.SPECIFIER, s.specifier)
        val okMode = if (s.mode == null) settings.delete(PrivateDns.MODE) else settings.put(PrivateDns.MODE, s.mode)
        return okSpec && okMode && current() == s
    }

    private fun save(c: DnsConfig) {
        val text = Json.encodeToString(DnsConfig.serializer(), c)
        writeAtomically(dir, file, text)
        mirrorDir?.let { m -> runCatching { writeAtomically(m, File(m, FILE), text) } }
    }

    private fun describe(s: DnsSetting): String = when {
        s.mode == null && s.specifier == null -> "automatic (not set)"
        s.mode == PrivateDns.MODE_HOSTNAME -> "server ${s.specifier}"
        else -> s.mode ?: "automatic"
    }

    private fun log(detail: String, ok: Boolean) {
        runCatching { log?.append(LogEntry(clock.instant().toString(), if (ok) LogKind.info else LogKind.error, null, detail, LogBy.user, ok)) }
    }

    private suspend fun guard(block: suspend () -> DnsResult): DnsResult = lock.withLock {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DnsResult(DnsOutcome.FAILED, "Private DNS: ${e.message ?: e::class.simpleName}")
        }
    }

    companion object {
        const val FILE = "dns.json"
        const val CHECK_TRIES = 4
        const val FIRST_WAIT_MS = 3_000L
        const val RETRY_WAIT_MS = 2_500L
    }
}
