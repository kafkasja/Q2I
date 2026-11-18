package dev.q2i.ui

import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import dev.q2i.bridge.BridgeState

@Composable
fun SettingsScreen(state: UiState, vm: MainViewModel, openSettings: (String) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        ScreenTitle("Settings")

        Panel {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("System connection", style = MaterialTheme.typography.titleLarge)
                val (text, color) = bridgeText(state.bridge)
                Text(text, style = MaterialTheme.typography.bodyLarge, color = color)
                Text(
                    "Q2I changes system apps through the headset's own debugging service. After a restart it " +
                        "reconnects by itself over wireless debugging; only the very first setup needs a PC.",
                    style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                )
                if (state.bridge is BridgeState.WaitingForAllow) {
                    Text(
                        "A prompt \"Allow USB debugging?\" is showing. Tick \"Always allow from this computer\" and choose Allow.",
                        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.warning,
                    )
                }
                if (state.bridge is BridgeState.WirelessDebuggingOff) {
                    Text(
                        "Q2I doesn't switch wireless debugging on by itself while you use the headset. Press Turn on to " +
                            "let Q2I make changes again.",
                        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                    )
                }
                if (state.bridge is BridgeState.Unavailable) {
                    Text(
                        "If it doesn't reconnect: make sure Wi-Fi is on, then press Reconnect. If that still fails, " +
                            "connect the headset to a PC and run q2i-setup once more. Anything you already changed stays in place.",
                        style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PrimaryButton(
                        if (state.bridge is BridgeState.WirelessDebuggingOff) "Turn on" else "Reconnect",
                        enabled = state.bridge !is BridgeState.Connected && state.bridge != BridgeState.Connecting,
                    ) { vm.reconnect() }
                }
            }
        }

        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Reconnect automatically after restart", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "After a restart, Q2I switches wireless debugging back on so it can reconnect without a PC. This keeps " +
                            "the headset's debugging service available on your Wi-Fi network. Turn this off to keep wireless " +
                            "debugging off after a restart; Q2I then only reconnects when you press Reconnect.",
                        style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                    )
                }
                Switch(state.autoReconnect, vm::setAutoReconnect)
            }
        }

        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Re-apply after updates", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "After a restart, if Meta switched something back on, Q2I turns it off again and notes it in Activity.",
                        style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim,
                    )
                }
                Switch(state.autoReapply, vm::setAutoReapply)
            }
        }

        Panel {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Meta settings", style = MaterialTheme.typography.titleLarge)
                Text("Shortcuts into the headset's own settings.", color = Q2IColors.textDim)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SecondaryButton("Settings") { openSettings(Settings.ACTION_SETTINGS) }
                    SecondaryButton("Apps") { openSettings(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS) }
                    SecondaryButton("Wi-Fi") { openSettings(Settings.ACTION_WIFI_SETTINGS) }
                    SecondaryButton("Developer options") { openSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) }
                }
            }
        }

        Panel {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("About", style = MaterialTheme.typography.titleLarge)
                val context = LocalContext.current
                val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
                Text("Q2I $version", style = MaterialTheme.typography.bodyLarge)
                Text(
                    "OS build ${state.osBuild} · " + if (state.catalogFound) "catalog found" else "no catalog for this build (read-only)",
                    color = Q2IColors.textDim,
                )
                Text(
                    "Unofficial and not affiliated with Meta. Every change is reversible: Profiles → Restore everything, " +
                        "or the q2i-restore script on a PC. A factory reset also undoes everything.",
                    color = Q2IColors.textDim,
                )
            }
        }
    }
}
