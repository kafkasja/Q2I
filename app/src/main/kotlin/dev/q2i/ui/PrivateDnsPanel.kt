package dev.q2i.ui

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.q2i.container
import dev.q2i.core.DnsChoice
import dev.q2i.core.DnsOutcome
import dev.q2i.core.DnsResult
import dev.q2i.core.DnsSetting
import dev.q2i.core.PrivateDns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class DnsUiState(
    val loaded: Boolean = false,
    val current: DnsSetting = DnsSetting(),
    /** Q2I changed Private DNS (Off puts back what was there before). */
    val changed: Boolean = false,
    /** What the headset had before Q2I's first change, when Q2I changed it. */
    val original: DnsSetting? = null,
    /** "Checking…" while a switch and its check run. */
    val busy: String? = null,
    /** One message for the snackbar, with Undo when [undo] is set. */
    val message: String? = null,
    val undo: DnsChoiceRequest? = null,
)

/** A choice to switch back to (Undo). */
@Immutable
data class DnsChoiceRequest(val choice: DnsChoice, val host: String?)

/** Settings > Internet: the Private DNS filters. */
class DnsViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    private val _state = MutableStateFlow(DnsUiState())
    val state: StateFlow<DnsUiState> = _state

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val (cur, cfg) = withContext(Dispatchers.IO) { runCatching { c.privateDns.current() }.getOrDefault(DnsSetting()) to c.privateDns.read() }
            _state.update { it.copy(loaded = true, current = cur, changed = cfg.original != null, original = cfg.original) }
        }
    }

    fun choose(choice: DnsChoice, custom: String? = null, undoable: Boolean = true) {
        if (_state.value.busy != null) return
        val before = _state.value.current
        val back = DnsChoiceRequest(PrivateDns.choiceOf(before), before.specifier)
        _state.update { it.copy(busy = if (choice == DnsChoice.OFF) "Switching off…" else "Switching and checking that Meta's servers still answer…") }
        viewModelScope.launch {
            val r = try {
                withContext(Dispatchers.IO) { c.privateDns.apply(choice, custom) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DnsResult(DnsOutcome.FAILED, "Something went wrong: ${e.message ?: e::class.simpleName}")
            }
            val worked = r.outcome == DnsOutcome.ON || r.outcome == DnsOutcome.RESTORED
            _state.update { it.copy(busy = null, message = r.message, undo = if (worked && undoable && back.choice != choice) back else null) }
            refresh()
        }
    }

    fun undo(req: DnsChoiceRequest) = choose(req.choice, req.host, undoable = false)

    fun clearMessage() = _state.update { it.copy(message = null, undo = null) }
}

private fun describe(s: DnsSetting): String = when (PrivateDns.choiceOf(s)) {
    DnsChoice.ADS -> "Block ads and trackers (${s.specifier})"
    DnsChoice.FAMILY -> "Family filter (${s.specifier})"
    DnsChoice.CUSTOM -> "Your server: ${s.specifier}"
    DnsChoice.OFF -> when (s.mode) {
        null -> "Off: automatic, as Meta ships the headset"
        "off" -> "Off"
        else -> "Off: automatic"
    }
}

/** Settings > Internet. Messages go to [main]'s snackbar, with Undo. */
@Composable
fun PrivateDnsPanel(main: MainViewModel) {
    val vm: DnsViewModel = viewModel()
    val s by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(s.message) {
        val text = s.message ?: return@LaunchedEffect
        val undo = s.undo
        main.message(text, undo?.let { "Undo" }, undo?.let { u -> { vm.undo(u) } })
        vm.clearMessage()
    }
    val now = PrivateDns.choiceOf(s.current)
    var custom by rememberSaveable { mutableStateOf("") }
    var showCustom by rememberSaveable { mutableStateOf(false) }
    val idle = s.busy == null && s.loaded
    Panel {
        Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
            Text("Filter ads and websites", style = MaterialTheme.typography.titleLarge)
            Text(
                "Blocks ads, trackers or adult websites for the whole headset: the browser, apps and games. It works by " +
                    "asking a filtering address book (DNS) for website addresses instead of your Wi-Fi's.",
                style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
            )
            Text(
                if (s.loaded) "Now: ${describe(s.current)}" else "Reading the current setting…",
                style = MaterialTheme.typography.bodyLarge,
            )
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Space.s), verticalAlignment = Alignment.CenterVertically) {
                Choice("Off", now == DnsChoice.OFF, enabled = idle) { showCustom = false; if (now != DnsChoice.OFF) vm.choose(DnsChoice.OFF) }
                Choice(DnsChoice.ADS.title, now == DnsChoice.ADS, enabled = idle) { showCustom = false; vm.choose(DnsChoice.ADS) }
                Choice(DnsChoice.FAMILY.title, now == DnsChoice.FAMILY, enabled = idle) { showCustom = false; vm.choose(DnsChoice.FAMILY) }
                Choice(DnsChoice.CUSTOM.title, now == DnsChoice.CUSTOM || showCustom, enabled = idle) {
                    showCustom = true
                    if (custom.isEmpty() && now == DnsChoice.CUSTOM) custom = s.current.specifier.orEmpty()
                }
            }
            if (showCustom) {
                val host = PrivateDns.normalizeHost(custom)
                Row(horizontalArrangement = Arrangement.spacedBy(Space.m), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        custom, { custom = it }, singleLine = true, textStyle = MaterialTheme.typography.bodyLarge,
                        label = { Text("Server name, such as dns.example.com") },
                        modifier = Modifier.weight(1f).widthIn(max = 520.dp).heightIn(min = TouchTarget),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { if (host != null && idle) vm.choose(DnsChoice.CUSTOM, host) }),
                        isError = custom.isNotBlank() && host == null,
                    )
                    PrimaryButton("Use this server", enabled = host != null && idle) { vm.choose(DnsChoice.CUSTOM, host) }
                }
                Text(
                    if (custom.isNotBlank() && host == null) "That isn't a server name. Use a name like dns.example.com, not a web address with spaces or an IP address."
                    else "A DNS-over-TLS server name from a service such as NextDNS or Control D.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (custom.isNotBlank() && host == null) Q2IColors.caution else Q2IColors.textDim,
                )
            }
            s.busy?.let { LoadingState(it) }
            Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                Text(
                    "Block ads and trackers uses AdGuard DNS. Family filter uses AdGuard's family servers: ads and adult " +
                        "websites blocked, and safe search on in search engines.",
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                )
                Text(
                    "Good to know: ads inside some free games may stop loading, and a few links may not open. Turn it off if " +
                        "something stops working. Meta's own servers are never blocked: after every switch Q2I checks that " +
                        "they still answer and switches back by itself if they don't. It needs Wi-Fi to check.",
                    style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                )
                if (s.changed && s.original != null) {
                    Text(
                        "Off puts back what the headset had before Q2I changed it: ${describe(s.original!!).replaceFirstChar { it.lowercase() }}. Undo everything does the same.",
                        style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                    )
                }
            }
        }
    }
}
