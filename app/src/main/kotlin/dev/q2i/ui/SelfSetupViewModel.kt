package dev.q2i.ui

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.q2i.bridge.BridgeState
import dev.q2i.bridge.PairResult
import dev.q2i.container
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** What the headset looks like right now, read once a second while the setup screen is open. */
data class SetupChecks(
    val wifi: Boolean = false,
    val developerOptions: Boolean = false,
    val wirelessDebugging: Boolean = false,
    val connected: Boolean = false,
)

/** One permission the setup gives Q2I, and whether giving it worked. */
data class GrantResult(val title: String, val ok: Boolean, val required: Boolean)

enum class SetupPhase { STEPS, PAIRING, GRANTING, DONE }

data class SelfSetupState(
    val checks: SetupChecks = SetupChecks(),
    val phase: SetupPhase = SetupPhase.STEPS,
    /** Plain-language problem with the last pairing attempt, or null. */
    val error: String? = null,
    /** Pairing worked but connecting didn't: retrying needs only a connect, not a new code. */
    val pairedNotConnected: Boolean = false,
    val grants: List<GrantResult> = emptyList(),
)

/**
 * Setup without a computer, all in the headset: developer options, wireless debugging, the pairing code, then the
 * same permissions the PC setup gives (so Q2I can switch wireless debugging back on after a restart).
 */
class SelfSetupViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    private val _state = MutableStateFlow(SelfSetupState())
    val state: StateFlow<SelfSetupState> = _state
    private var poll: Job? = null

    /** Re-reads the checks every second while the screen is visible (the user flips switches in another window). */
    fun startWatching() {
        if (poll?.isActive == true) return
        poll = viewModelScope.launch {
            while (isActive) {
                val checks = read(getApplication())
                _state.update { it.copy(checks = checks) }
                delay(1_000)
            }
        }
    }

    fun stopWatching() {
        poll?.cancel()
        poll = null
    }

    fun pair(code: String) {
        val digits = code.filter(Char::isDigit)
        if (digits.length != 6) {
            _state.update { it.copy(error = "The code has 6 numbers. Type all 6.") }
            return
        }
        if (_state.value.phase == SetupPhase.PAIRING || _state.value.phase == SetupPhase.GRANTING) return
        _state.update { it.copy(phase = SetupPhase.PAIRING, error = null, pairedNotConnected = false) }
        viewModelScope.launch {
            try {
                when (val r = c.bridge.pair(digits)) {
                    PairResult.NoPairingWindow -> fail(
                        "Q2I can't see the pairing window. In Wireless debugging, tap \"Pair device with pairing code\" " +
                            "and keep that window open while you type the code here.",
                    )
                    is PairResult.Refused -> fail(
                        "That code didn't work. Check the 6 numbers. If the window with the code closed, open it again for a new code.",
                    )
                    PairResult.Paired -> connectThenGrant()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail("Something went wrong: ${e.message ?: e.javaClass.simpleName}. Press Try again.")
            }
        }
    }

    /** After "paired, but couldn't connect": connect again without a new code. */
    fun connectAgain() {
        if (_state.value.phase != SetupPhase.STEPS) return
        _state.update { it.copy(phase = SetupPhase.PAIRING, error = null) }
        viewModelScope.launch {
            try {
                connectThenGrant()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail("Something went wrong: ${e.message ?: e.javaClass.simpleName}. Press Try again.", paired = true)
            }
        }
    }

    private suspend fun connectThenGrant() {
        val b = c.bridge.connect(allowTcp = false)
        if (b is BridgeState.Connected) grant()
        else fail("Paired, but Q2I couldn't connect yet. Make sure Wi-Fi and Wireless debugging are still on, then press Connect again.", paired = true)
    }

    /** Opening the screen again starts fresh (unless a pairing or the permissions are still running). */
    fun onOpen() {
        val p = _state.value.phase
        if (p == SetupPhase.STEPS || p == SetupPhase.DONE) _state.update { SelfSetupState(checks = it.checks) }
    }

    /** Already connected (for example paired before): only give the permissions. */
    fun grantOnly() {
        if (_state.value.phase == SetupPhase.GRANTING) return
        viewModelScope.launch { grant() }
    }

    private fun fail(text: String, paired: Boolean = false) =
        _state.update { it.copy(phase = SetupPhase.STEPS, error = text, pairedNotConnected = paired) }

    private suspend fun grant() {
        _state.update { it.copy(phase = SetupPhase.GRANTING, error = null, pairedNotConnected = false) }
        val pkg = getApplication<Application>().packageName
        val results = GRANTS.map { g ->
            val r = c.bridge.run(g.command(pkg))
            GrantResult(g.title, r.ok, g.required)
        }
        _state.update { it.copy(phase = SetupPhase.DONE, grants = results, checks = read(getApplication())) }
    }

    private fun read(ctx: Context): SetupChecks {
        val cr = ctx.contentResolver
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val wifi = runCatching {
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }.getOrDefault(false)
        return SetupChecks(
            wifi = wifi,
            developerOptions = Settings.Global.getInt(cr, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1,
            wirelessDebugging = Settings.Global.getInt(cr, "adb_wifi_enabled", 0) == 1,
            connected = c.bridge.isConnected,
        )
    }

    private class Grant(val title: String, val required: Boolean, val command: (String) -> String)

    private companion object {
        /** The same list as tools/q2i-setup.sh and the browser setup. */
        val GRANTS = listOf(
            Grant("Reconnect by itself after a restart", true) { "pm grant $it android.permission.WRITE_SECURE_SETTINGS" },
            Grant("See which apps you use", true) { "appops set $it GET_USAGE_STATS allow" },
            Grant("List running apps", false) { "pm grant $it android.permission.PACKAGE_USAGE_STATS" },
            Grant("Read heat, controllers and battery details", false) { "pm grant $it android.permission.DUMP" },
            Grant("Battery statistics", false) { "pm grant $it android.permission.BATTERY_STATS" },
            Grant("Find old recordings and downloads to clean up", false) { "appops set $it MANAGE_EXTERNAL_STORAGE allow" },
            Grant("Notifications", false) { "pm grant $it android.permission.POST_NOTIFICATIONS" },
            Grant("Pause system updates", false) { "appops set $it ACTIVATE_VPN allow" },
        )
    }
}
