package dev.q2i.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import dev.q2i.bridge.BridgeState
import dev.q2i.core.AppInfo
import dev.q2i.core.AppState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Minimum height for anything clickable: easy to hit with a controller ray. */
val TouchTarget = 56.dp

@Composable
fun ScreenTitle(title: String, subtitle: String? = null, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineMedium)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
        }
        trailing()
    }
}

@Composable
fun PrimaryButton(text: String, enabled: Boolean = true, onClick: () -> Unit) =
    Button(onClick, enabled = enabled, modifier = Modifier.heightIn(min = TouchTarget)) { Text(text) }

@Composable
fun SecondaryButton(text: String, enabled: Boolean = true, color: Color = Q2IColors.text, onClick: () -> Unit) =
    OutlinedButton(
        onClick, enabled = enabled, modifier = Modifier.heightIn(min = TouchTarget),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = color),
    ) { Text(text) }

@Composable
fun Panel(modifier: Modifier = Modifier, accent: Color? = null, content: @Composable () -> Unit) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Q2IColors.surface),
    ) {
        Row(Modifier.height(IntrinsicSize.Min)) {
            if (accent != null) Box(Modifier.width(6.dp).fillMaxHeight().background(accent))
            Box(Modifier.padding(20.dp)) { content() }
        }
    }
}

@Composable
fun Badge(text: String, color: Color) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = color,
        modifier = Modifier
            .background(color.copy(alpha = 0.15f), RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

@Composable
fun StateBadge(app: AppInfo) = when (app.state) {
    AppState.DISABLED -> Badge("Off", Q2IColors.danger)
    AppState.SLEEPING -> Badge("Deep sleep", Q2IColors.sleep)
    AppState.NORMAL -> if (app.runningNow) Badge("Running", Q2IColors.info) else Badge("On", Q2IColors.textDim)
}

@Composable
fun Stat(value: String, label: String, modifier: Modifier = Modifier, color: Color = Q2IColors.text) {
    Column(modifier.background(Q2IColors.surface, RoundedCornerShape(16.dp)).padding(18.dp)) {
        Text(value, style = MaterialTheme.typography.headlineMedium, color = color, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
    }
}

@Composable
fun Banner(icon: ImageVector, text: String, color: Color, action: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().background(color.copy(alpha = 0.12f), RoundedCornerShape(14.dp)).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, null, tint = color)
        Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        action?.invoke()
    }
}

@Composable
fun AppIcon(pkg: String, size: Int = 48) {
    val context = LocalContext.current
    val icon by produceState<ImageBitmap?>(null, pkg) {
        value = withContext(Dispatchers.IO) {
            runCatching { context.packageManager.getApplicationIcon(pkg).toBitmap(128, 128).asImageBitmap() }.getOrNull()
        }
    }
    val m = Modifier.size(size.dp)
    icon?.let { Image(it, null, m) } ?: Box(m.background(Q2IColors.surfaceHigh, RoundedCornerShape(12.dp)))
}

fun bridgeText(b: BridgeState): Pair<String, Color> = when (b) {
    is BridgeState.Connected -> "Connected (${b.transport.title})" to Q2IColors.accent
    BridgeState.Connecting -> "Connecting…" to Q2IColors.info
    BridgeState.WaitingForAllow -> "Waiting for you to tap \"Allow\" on the debugging prompt" to Q2IColors.warning
    is BridgeState.Unavailable -> "Not connected: ${b.reason}" to Q2IColors.warning
    is BridgeState.WirelessDebuggingOff ->
        "Wireless debugging is off. Turn it on to let Q2I make changes." to Q2IColors.warning
}

@Composable
fun Gap(h: Int = 16) = Spacer(Modifier.size(h.dp))
