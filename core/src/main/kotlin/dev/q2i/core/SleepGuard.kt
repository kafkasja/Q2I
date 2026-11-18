package dev.q2i.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.time.Clock

/** Radio switches through the bridge (Android 14 shell commands). */
object RadioCommands {
    const val WIFI_OFF = "cmd wifi set-wifi-enabled disabled"
    const val WIFI_ON = "cmd wifi set-wifi-enabled enabled"
    const val BLUETOOTH_OFF = "cmd bluetooth_manager disable"
    const val BLUETOOTH_ON = "cmd bluetooth_manager enable"
}

/** What the app reads itself (no bridge): WifiManager, Settings.Global bluetooth_on. null = can't tell. */
interface RadioIo {
    fun wifiOn(): Boolean?
    fun bluetoothOn(): Boolean?
}

/** The situation when the headset has been asleep for the settle time. */
data class SleepContext(
    /**
     * Q2I can reach the headset's shell without Wi-Fi: adbd listens on 127.0.0.1:5555 (opened by the PC setup,
     * until the next restart). Without it, Wi-Fi off could never be undone by Q2I, so Wi-Fi stays on.
     */
    val loopbackReady: Boolean,
    /** A game or app is downloading or installing: Wi-Fi off would stop it. */
    val downloading: Boolean,
    /** Another ADB client (a PC over Wi-Fi) is connected; null = couldn't check. */
    val pcConnected: Boolean?,
    /** Q2I keeps the headset awake for downloads: the sleep guard stays out of the way. */
    val keepAwake: Boolean,
    /** Wireless debugging is on now (Android switches it off together with Wi-Fi). */
    val adbWifiOn: Boolean,
)

data class SleepPlan(val wifiOff: Boolean, val bluetoothOff: Boolean, val wifiSkipped: String? = null)

data class WakePlan(val wifiOn: Boolean, val bluetoothOn: Boolean) {
    val any: Boolean get() = wifiOn || bluetoothOn
}

sealed interface PowerOffDecision {
    data object Go : PowerOffDecision
    data class Skip(val reason: String) : PowerOffDecision
}

object SleepGuardPolicy {
    /** The headset must stay asleep this long before Wi-Fi or Bluetooth go off (a quick lift doesn't count). */
    const val SETTLE_MS = 5 * 60_000L
    val POWER_OFF_HOURS = listOf(0, 2, 4, 8, 12)
    const val RECOMMENDED_HOURS = 8

    fun validHours(h: Int): Int = if (h in POWER_OFF_HOURS) h else 0

    fun plan(config: PowerGuardConfig, wifiOn: Boolean?, bluetoothOn: Boolean?, ctx: SleepContext): SleepPlan {
        if (ctx.keepAwake) return SleepPlan(false, false)
        val bt = config.bluetoothOff && bluetoothOn == true
        if (!config.wifiOff || wifiOn != true) return SleepPlan(false, bt)
        val skip = when {
            ctx.downloading -> "a download is running"
            ctx.pcConnected != false -> if (ctx.pcConnected == null) "Q2I couldn't check for a computer connection" else "a computer is connected over Wi-Fi"
            !ctx.loopbackReady -> "Q2I's backup connection isn't open, so it couldn't turn Wi-Fi back on"
            else -> null
        }
        return SleepPlan(skip == null, bt, skip)
    }

    /** Only what Q2I switched off and is still off. */
    fun wake(j: SleepJournal?, wifiOn: Boolean?, bluetoothOn: Boolean?): WakePlan {
        if (j == null) return WakePlan(false, false)
        return WakePlan(j.wifiOffByQ2i && wifiOn != true, j.bluetoothOffByQ2i && bluetoothOn != true)
    }

    /**
     * Power off is due when the option is on, the headset is still asleep in the same sleep it was scheduled for,
     * nothing keeps it awake, no download runs, and it isn't charging (unless the user allowed that).
     */
    fun powerOff(
        config: PowerGuardConfig,
        scheduledFor: Long,
        currentSleepId: Long?,
        interactive: Boolean,
        plugged: Boolean,
        keepAwake: Boolean,
        downloading: Boolean,
    ): PowerOffDecision = when {
        config.powerOffHours <= 0 -> PowerOffDecision.Skip("the option is off")
        interactive -> PowerOffDecision.Skip("the headset is awake")
        currentSleepId == null || currentSleepId != scheduledFor -> PowerOffDecision.Skip("the headset woke up since")
        keepAwake -> PowerOffDecision.Skip("Q2I keeps it awake for downloads")
        downloading -> PowerOffDecision.Skip("a download is running")
        plugged && !config.powerOffWhenPlugged -> PowerOffDecision.Skip("it is charging")
        else -> PowerOffDecision.Go
    }

    fun powerOffDelayMs(hours: Int): Long = hours * 3_600_000L

    /** A download count Q2I couldn't read counts as "downloading": never cut a download or power off on a guess. */
    fun downloading(count: Int?): Boolean = count == null || count > 0
}

data class SleepResult(val wifiOff: Boolean, val bluetoothOff: Boolean, val note: String?)

data class WakeResult(val ok: Boolean, val wifiRestored: Boolean, val bluetoothRestored: Boolean, val adbWifiWasOn: Boolean, val message: String)

/**
 * The sleep guard's headset changes. Every change is journalled in power.json before its command runs; waking
 * switches back only what Q2I switched off. Bluetooth goes first and Wi-Fi last, because Wi-Fi off ends a
 * wireless-debugging connection (the commands then run over the loopback connection).
 */
class SleepGuard(
    private val shell: Shell,
    private val store: PowerGuardStore,
    private val radios: RadioIo,
    private val log: ActionLog?,
    private val clock: Clock,
    private val verifyDelayMs: Long = 500,
) {
    /**
     * Switches off what the options ask for. [stillAsleep] is checked right before each command: a headset that woke
     * up meanwhile keeps its radios. A command that was sent stays recorded even when the radio doesn't read as off
     * in time (wake only switches on a radio that reads off, so this is harmless and never leaves one off unrecorded).
     */
    suspend fun applySleep(sleepId: Long, boot: Int, ctx: SleepContext, stillAsleep: () -> Boolean = { true }): SleepResult {
        val s = store.read()
        val wifiNow = radios.wifiOn()
        val btNow = radios.bluetoothOn()
        val plan = SleepGuardPolicy.plan(s.config, wifiNow, btNow, ctx)
        if (!plan.wifiOff && !plan.bluetoothOff) {
            plan.wifiSkipped?.let { logInfo(log, now(), "Sleep guard kept Wi-Fi on: $it", true, by = LogBy.auto) }
            return SleepResult(false, false, plan.wifiSkipped)
        }
        if (!stillAsleep()) return SleepResult(false, false, "the headset woke up")
        // Journal first: what is about to be switched off.
        val prior = s.sleep?.takeIf { it.sleepId == sleepId }
        store.update {
            it.copy(
                sleep = SleepJournal(
                    sleepId, prior?.at ?: now(), boot,
                    wifiOffByQ2i = (prior?.wifiOffByQ2i == true) || plan.wifiOff,
                    bluetoothOffByQ2i = (prior?.bluetoothOffByQ2i == true) || plan.bluetoothOff,
                    adbWifiWasOn = (prior?.adbWifiWasOn == true) || (plan.wifiOff && ctx.adbWifiOn),
                ),
            )
        }
        var btSent = false
        var btOff = false
        if (plan.bluetoothOff) {
            if (stillAsleep()) {
                btSent = true
                run(RadioCommands.BLUETOOTH_OFF)
                btOff = settles { radios.bluetoothOn() == false }
            } else if (prior?.bluetoothOffByQ2i != true) {
                store.update { it.copy(sleep = it.sleep?.copy(bluetoothOffByQ2i = false)) }
            }
        }
        var wifiSent = false
        var wifiOff = false
        if (plan.wifiOff) {
            if (stillAsleep()) {
                wifiSent = true
                // The reply may never come when the command's own connection runs over Wi-Fi: the radio state decides.
                run(RadioCommands.WIFI_OFF)
                wifiOff = settles { radios.wifiOn() == false }
            } else if (prior?.wifiOffByQ2i != true) {
                store.update { it.copy(sleep = it.sleep?.copy(wifiOffByQ2i = false, adbWifiWasOn = prior?.adbWifiWasOn == true)) }
            }
        }
        // Nothing was sent and nothing older waits: no journal is left behind.
        store.update { st -> if (st.sleep?.pending == false) st.copy(sleep = null) else st }
        val parts = listOfNotNull("Wi-Fi".takeIf { wifiOff }, "Bluetooth".takeIf { btOff })
        if (parts.isNotEmpty()) logInfo(log, now(), "Sleep guard: turned ${parts.joinToString(" and ")} off while the headset sleeps", true, by = LogBy.auto)
        if (wifiSent && !wifiOff) logInfo(log, now(), "Sleep guard: Wi-Fi didn't read as off yet", false, by = LogBy.auto)
        if (btSent && !btOff) logInfo(log, now(), "Sleep guard: Bluetooth didn't read as off yet", false, by = LogBy.auto)
        plan.wifiSkipped?.let { logInfo(log, now(), "Sleep guard kept Wi-Fi on: $it", true, by = LogBy.auto) }
        return SleepResult(wifiOff, btOff, plan.wifiSkipped)
    }

    /** Switches back on what Q2I switched off. The journal is cleared only for what is confirmed back on. */
    suspend fun wake(why: String = "the headset woke up"): WakeResult {
        val j = store.read().sleep ?: return WakeResult(true, false, false, false, "")
        val plan = SleepGuardPolicy.wake(j, radios.wifiOn(), radios.bluetoothOn())
        var btBack = !plan.bluetoothOn
        var wifiBack = !plan.wifiOn
        if (plan.bluetoothOn) {
            run(RadioCommands.BLUETOOTH_ON)
            btBack = settles { radios.bluetoothOn() == true }
        }
        if (plan.wifiOn) {
            run(RadioCommands.WIFI_ON)
            wifiBack = settles { radios.wifiOn() == true }
        }
        store.update { s ->
            val cur = s.sleep ?: return@update s
            val next = cur.copy(
                wifiOffByQ2i = cur.wifiOffByQ2i && !wifiBack,
                bluetoothOffByQ2i = cur.bluetoothOffByQ2i && !btBack,
            )
            s.copy(sleep = if (next.pending) next else null)
        }
        val back = listOfNotNull("Wi-Fi".takeIf { plan.wifiOn && wifiBack }, "Bluetooth".takeIf { plan.bluetoothOn && btBack })
        val left = listOfNotNull("Wi-Fi".takeIf { !wifiBack }, "Bluetooth".takeIf { !btBack })
        if (back.isNotEmpty()) logInfo(log, now(), "Sleep guard: turned ${back.joinToString(" and ")} back on ($why)", true, by = LogBy.auto)
        if (left.isNotEmpty()) logInfo(log, now(), "Sleep guard: couldn't turn ${left.joinToString(" and ")} back on yet", false, by = LogBy.auto)
        val ok = left.isEmpty()
        return WakeResult(
            ok, plan.wifiOn && wifiBack, plan.bluetoothOn && btBack, j.adbWifiWasOn && j.wifiOffByQ2i,
            if (ok) "" else "${left.joinToString(" and ")} ${if (left.size == 1) "is" else "are"} still off. Turn it on in the headset's quick settings, or try again.",
        )
    }

    private suspend fun settles(check: () -> Boolean): Boolean {
        repeat(VERIFY_TRIES) { i ->
            if (check()) return true
            if (i < VERIFY_TRIES - 1) delay(verifyDelayMs)
        }
        return false
    }

    private fun now() = clock.instant().toString()

    private suspend fun run(cmd: String): ShellResult? = try {
        shell.run(cmd)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    companion object {
        const val VERIFY_TRIES = 10
    }
}
