package dev.q2i.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File
import java.time.Clock

/** Android's Do not disturb levels, as `settings get global zen_mode` reports them and `cmd notification set_dnd` sets them. */
@Serializable
enum class DndMode(val zen: Int, val arg: String) {
    @SerialName("off") OFF(0, "off"),
    @SerialName("priority") PRIORITY(1, "priority"),
    @SerialName("none") NONE(2, "none"),
    @SerialName("alarms") ALARMS(3, "alarms");

    companion object {
        fun ofZen(v: Int): DndMode? = entries.firstOrNull { it.zen == v }
    }
}

/** Do not disturb was switched on for session [sessionId]; [previous] is what to put back. Written before the change. */
@Serializable
data class QuietJournal(val sessionId: Long, val pkg: String, val previous: DndMode, val setAt: String)

/** quiet.json */
@Serializable
data class QuietConfig(val schema: Int = 1, val enabled: Boolean = false, val journal: QuietJournal? = null)

object QuietCommands {
    const val READ = "settings get global zen_mode"
    fun set(mode: DndMode) = "cmd notification set_dnd ${mode.arg}"

    /** `settings get global zen_mode` → mode; null for anything else (an error, "null", a future value). */
    fun parse(stdout: String): DndMode? = stdout.trim().lineSequence().firstOrNull()?.trim()?.toIntOrNull()?.let(DndMode::ofZen)
}

enum class QuietOutcome {
    /** Quiet mode is off, or the app isn't a VR game. */
    SKIPPED,
    /** Do not disturb was already on: nothing changed and nothing will be put back. */
    ALREADY_QUIET,
    ON,
    /** Ended: Do not disturb is back as it was (or the user changed it during the game, which Q2I leaves alone). */
    RESTORED,
    /** Not done (no connection, command refused); the reason is in [QuietResult.message]. */
    FAILED,
}

data class QuietResult(val outcome: QuietOutcome, val message: String = "")

/**
 * Quiet mode: Android's Do not disturb (priority only) while a game started from Q2I runs, put back when the session
 * ends. The previous level is journalled in quiet.json before anything changes, so a crash or a lost connection is
 * repaired on the next end call (the app calls [end] with no session when Q2I comes back to the front).
 */
class QuietMode(
    private val shell: Shell,
    private val dir: File,
    private val log: ActionLog?,
    private val clock: Clock,
    /** The PC-readable copy (q2i-restore puts Do not disturb back from it); never read back. */
    private val mirrorDir: File? = null,
) {
    private val file = File(dir, FILE)
    private val lock = Mutex()

    fun read(): QuietConfig = parseFile(file, QuietConfig.serializer()) ?: QuietConfig()

    val enabled: Boolean get() = read().enabled

    /** A Do not disturb change still waits to be put back. */
    val pending: Boolean get() = read().journal != null

    fun setEnabled(on: Boolean) = write(read().copy(enabled = on))

    /** Session [sessionId] of [pkg] starts. Never throws (except cancellation). */
    suspend fun start(sessionId: Long, pkg: String): QuietResult = lock.withLock {
        guard {
            val cfg = read()
            if (!cfg.enabled) return@guard QuietResult(QuietOutcome.SKIPPED)
            val now = readMode() ?: return@guard QuietResult(QuietOutcome.FAILED, "Q2I couldn't read Do not disturb")
            val pendingJournal = cfg.journal
            if (pendingJournal != null) {
                // A newer game replaced one that set it: keep the original level, hand the session over.
                write(cfg.copy(journal = pendingJournal.copy(sessionId = sessionId, pkg = pkg)))
                if (now == DndMode.PRIORITY) return@guard QuietResult(QuietOutcome.ON)
            } else {
                if (now != DndMode.OFF) return@guard QuietResult(QuietOutcome.ALREADY_QUIET)
                write(cfg.copy(journal = QuietJournal(sessionId, pkg, now, clock.instant().toString())))
            }
            val r = run(QuietCommands.set(DndMode.PRIORITY))
            if (r?.ok == true && settlesTo(DndMode.PRIORITY)) {
                log(pkg, "Quiet mode: Do not disturb on while you play", true)
                QuietResult(QuietOutcome.ON)
            } else {
                // Nothing to put back when it never changed.
                if (pendingJournal == null && readMode() == DndMode.OFF) write(read().copy(journal = null))
                val why = r?.message?.ifBlank { null } ?: "no connection"
                log(pkg, "Quiet mode: couldn't switch Do not disturb on ($why)", false)
                QuietResult(QuietOutcome.FAILED, "Q2I couldn't switch Do not disturb on")
            }
        }
    }

    /**
     * Puts Do not disturb back for session [sessionId], or for any session when null (Q2I is in front and no game
     * is watched). [current]: the newest launch Q2I knows of. A journal written for a session that is neither
     * [sessionId] nor [current] is orphaned (its watcher was replaced or never ran) and is ended too, so Do not
     * disturb can't stay on with no session left to put it back. Leaves it alone when the user changed it during
     * the game. Keeps the journal on failure.
     */
    suspend fun end(sessionId: Long?, current: Long? = null): QuietResult = lock.withLock {
        guard {
            val j = read().journal ?: return@guard QuietResult(QuietOutcome.SKIPPED)
            if (sessionId != null && j.sessionId != sessionId && (current == null || j.sessionId == current)) {
                return@guard QuietResult(QuietOutcome.SKIPPED)
            }
            val now = readMode() ?: return@guard QuietResult(QuietOutcome.FAILED, "Q2I couldn't read Do not disturb")
            if (now != DndMode.PRIORITY) {
                write(read().copy(journal = null))
                log(j.pkg, "Quiet mode: Do not disturb was changed during the game, so Q2I left it as it is", true)
                return@guard QuietResult(QuietOutcome.RESTORED)
            }
            val r = run(QuietCommands.set(j.previous))
            if (r?.ok == true && settlesTo(j.previous)) {
                write(read().copy(journal = null))
                log(j.pkg, "Quiet mode: Do not disturb is back to ${j.previous.arg}", true)
                QuietResult(QuietOutcome.RESTORED)
            } else {
                QuietResult(QuietOutcome.FAILED, "Do not disturb is still on; Q2I tries again when you come back to it")
            }
        }
    }

    private suspend fun readMode(): DndMode? = run(QuietCommands.READ)?.takeIf { it.ok }?.let { QuietCommands.parse(it.stdout) }

    /** The setting can lag the command by a moment. */
    private suspend fun settlesTo(want: DndMode): Boolean {
        repeat(VERIFY_TRIES) { i ->
            if (readMode() == want) return true
            if (i < VERIFY_TRIES - 1) delay(VERIFY_DELAY_MS)
        }
        return false
    }

    private suspend fun run(cmd: String): ShellResult? = try {
        shell.run(cmd)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun write(c: QuietConfig) {
        val text = Json.encodeToString(QuietConfig.serializer(), c)
        writeAtomically(dir, file, text)
        mirrorDir?.let { m -> runCatching { writeAtomically(m, File(m, FILE), text) } }
    }

    private fun log(pkg: String, detail: String, ok: Boolean) {
        runCatching { log?.append(LogEntry(clock.instant().toString(), LogKind.info, pkg, detail, LogBy.user, ok)) }
    }

    private suspend fun guard(block: suspend () -> QuietResult): QuietResult = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        QuietResult(QuietOutcome.FAILED, "Quiet mode failed: ${e.message ?: e::class.simpleName}")
    }

    companion object {
        const val FILE = "quiet.json"

        /** A cheap check for the periodic job: quiet.json in [dir] still holds a level to put back. */
        fun pendingIn(dir: File): Boolean = parseFile(File(dir, FILE), QuietConfig.serializer())?.journal != null
        const val VERIFY_TRIES = 4
        const val VERIFY_DELAY_MS = 250L
    }
}
