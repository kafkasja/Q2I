package dev.q2i.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.q2i.bridge.BridgeState
import dev.q2i.core.AppInfo
import dev.q2i.core.AppState
import dev.q2i.data.AppIcons
import androidx.compose.runtime.getValue

/** Minimum height for primary targets: easy to hit with a controller ray. */
val TouchTarget = 56.dp

/** Minimum height for secondary targets (chips, rows inside a list). */
val SmallTarget = 48.dp

// ---- State helpers (UI-side; read-only and busy are separate things) ----

/** Q2I can change the headset: Q2I's connection is up and the catalog knows this OS build. */
val UiState.canWrite: Boolean get() = bridge is BridgeState.Connected && catalogFound

/** No action is running. */
val UiState.idle: Boolean get() = busy == null

/** Why Q2I is read-only right now, or null when it can make changes. */
data class ReadOnly(val text: String, val actionLabel: String?, val enablesWireless: Boolean)

fun readOnlyReason(bridge: BridgeState, catalogFound: Boolean, osBuild: String): ReadOnly? = when {
    !catalogFound -> ReadOnly(
        "Look only: Q2I doesn't know this headset version yet ($osBuild), so it shows information and changes nothing.",
        null, false,
    )
    bridge is BridgeState.Connected -> null
    bridge is BridgeState.Connecting -> ReadOnly("Q2I is connecting so it can make changes…", null, false)
    bridge is BridgeState.WaitingForAllow -> ReadOnly(
        "Look for a message in the headset that asks to allow access, and choose Allow. Until then Q2I can only look.", null, false,
    )
    bridge is BridgeState.WirelessDebuggingOff -> ReadOnly(
        "Q2I can only look right now: its connection is switched off. Press Let Q2I make changes. Everything you changed stays in place.",
        "Let Q2I make changes", true,
    )
    bridge is BridgeState.Unavailable -> ReadOnly(
        "Q2I can only look right now: it lost its connection. Everything you changed stays in place.",
        "Reconnect", true,
    )
    else -> null
}

fun UiState.readOnly(): ReadOnly? = readOnlyReason(bridge, catalogFound, osBuild)

// ---- Interaction ----

/**
 * The one way to give a custom surface hover and focus feedback: clips to [shape], fills [background],
 * draws a hover layer and, when focused by D-pad or keyboard, a 3 dp focus ring. Pair it with
 * clickable/selectable/toggleable using the same [interaction] (see [clickableSurface] and friends).
 */
@Composable
fun Modifier.pointerSurface(
    shape: Shape,
    interaction: MutableInteractionSource,
    background: Color = Color.Transparent,
): Modifier {
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val layer = when {
        focused -> Q2IColors.focusLayer
        hovered -> Q2IColors.hoverLayer
        else -> Color.Transparent
    }
    return this
        .then(if (focused) Modifier.border(3.dp, Q2IColors.focus, shape) else Modifier)
        .clip(shape)
        .background(background)
        .background(layer)
}

@Composable
fun Modifier.clickableSurface(
    shape: Shape,
    background: Color = Color.Transparent,
    enabled: Boolean = true,
    role: Role = Role.Button,
    onClick: () -> Unit,
): Modifier {
    val src = remember { MutableInteractionSource() }
    return pointerSurface(shape, src, background)
        .clickable(interactionSource = src, indication = ripple(), enabled = enabled, role = role, onClick = onClick)
}

/** Selection stays focusable when selected; selecting the selected item again does nothing. */
@Composable
fun Modifier.selectableSurface(
    selected: Boolean,
    shape: Shape,
    background: Color = Color.Transparent,
    enabled: Boolean = true,
    role: Role = Role.RadioButton,
    onClick: () -> Unit,
): Modifier {
    val src = remember { MutableInteractionSource() }
    return pointerSurface(shape, src, background)
        .selectable(selected, interactionSource = src, indication = ripple(), enabled = enabled, role = role) {
            if (!selected || role != Role.RadioButton) onClick()
        }
}

@Composable
fun Modifier.toggleableSurface(
    value: Boolean,
    shape: Shape,
    background: Color = Color.Transparent,
    enabled: Boolean = true,
    role: Role = Role.Checkbox,
    onValueChange: (Boolean) -> Unit,
): Modifier {
    val src = remember { MutableInteractionSource() }
    return pointerSurface(shape, src, background)
        .toggleable(value, interactionSource = src, indication = ripple(), enabled = enabled, role = role, onValueChange = onValueChange)
}

// ---- Layout ----

@Composable
fun ScreenTitle(title: String, subtitle: String? = null, trailing: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(bottom = Space.l),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineMedium)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
        }
        trailing()
    }
}

/** A section title with an optional caption and trailing controls. */
@Composable
fun SectionHeader(title: String, caption: String? = null, modifier: Modifier = Modifier, trailing: @Composable () -> Unit = {}) {
    Row(
        modifier.fillMaxWidth().padding(bottom = Space.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            if (caption != null) Text(caption, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        }
        trailing()
    }
}

@Composable
fun Panel(
    modifier: Modifier = Modifier,
    accent: Color? = null,
    padding: Dp = Space.xl,
    content: @Composable () -> Unit,
) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.panel)).background(Q2IColors.surface).height(IntrinsicSize.Min),
    ) {
        if (accent != null) Box(Modifier.width(6.dp).fillMaxHeight().background(accent))
        Box(Modifier.weight(1f).padding(padding)) { content() }
    }
}

@Composable
fun Gap(h: Dp = Space.l) = Spacer(Modifier.size(h))

// ---- Buttons ----

private val ButtonShape = RoundedCornerShape(12.dp)
private val ButtonPadding = PaddingValues(horizontal = Space.xl, vertical = Space.m)

@Composable
private fun focusRing(src: MutableInteractionSource): Modifier {
    val focused by src.collectIsFocusedAsState()
    return if (focused) Modifier.border(3.dp, Q2IColors.text, ButtonShape) else Modifier
}

/** The main action on a screen or dialog. Name it with the exact verb ("Apply 23 changes"). */
@Composable
fun PrimaryButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    Button(
        onClick, modifier.heightIn(min = TouchTarget).then(focusRing(src)), enabled = enabled, shape = ButtonShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = Q2IColors.action, contentColor = Q2IColors.onAction,
            disabledContainerColor = Q2IColors.surfaceRaised, disabledContentColor = Q2IColors.textDim.copy(alpha = 0.7f),
        ),
        contentPadding = ButtonPadding, interactionSource = src,
    ) { Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1) }
}

@Composable
fun SecondaryButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    OutlinedButton(
        onClick, modifier.heightIn(min = TouchTarget).then(focusRing(src)), enabled = enabled, shape = ButtonShape,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Q2IColors.text, disabledContentColor = Q2IColors.textDim.copy(alpha = 0.6f)),
        border = BorderStroke(1.5.dp, if (enabled) Q2IColors.outline else Q2IColors.outline.copy(alpha = 0.5f)),
        contentPadding = ButtonPadding, interactionSource = src,
    ) { Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1) }
}

/** Destructive or broad actions: Restore everything, Uninstall, Delete. */
@Composable
fun DangerButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    Button(
        onClick, modifier.heightIn(min = TouchTarget).then(focusRing(src)), enabled = enabled, shape = ButtonShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = Q2IColors.danger, contentColor = Q2IColors.onDanger,
            disabledContainerColor = Q2IColors.surfaceRaised, disabledContentColor = Q2IColors.textDim.copy(alpha = 0.7f),
        ),
        contentPadding = ButtonPadding, interactionSource = src,
    ) { Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1) }
}

/** Low-emphasis action (Cancel, Undo, Not now, More). */
@Composable
fun QuietButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, color: Color = Q2IColors.action, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    TextButton(
        onClick, modifier.heightIn(min = TouchTarget).then(focusRing(src)), enabled = enabled, shape = ButtonShape,
        colors = ButtonDefaults.textButtonColors(contentColor = color, disabledContentColor = Q2IColors.textDim.copy(alpha = 0.6f)),
        contentPadding = PaddingValues(horizontal = Space.l, vertical = Space.m), interactionSource = src,
    ) { Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1) }
}

/**
 * An icon-only action (More, Clear, Previous, Refresh). Same hover layer and focus ring as every other surface;
 * [description] is what a screen reader says and must name the action ("More for Beat Saber").
 */
@Composable
fun IconAction(
    icon: ImageVector,
    description: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    size: Dp = SmallTarget,
    tint: Color = Q2IColors.text,
    background: Color = Color.Transparent,
    onClick: () -> Unit,
) {
    Box(
        modifier.size(size).clickableSurface(CircleShape, background, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, tint = if (enabled) tint else Q2IColors.textDim.copy(alpha = 0.5f))
    }
}

// ---- Chips and choices ----

/** A small selectable chip (filters, ranges, options). Selected = filled with the action colour. */
@Composable
fun Choice(text: String, selected: Boolean, enabled: Boolean = true, role: Role = Role.RadioButton, onClick: () -> Unit) {
    val shape = RoundedCornerShape(Radius.chip)
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        maxLines = 1,
        color = when {
            selected -> Q2IColors.onAction
            enabled -> Q2IColors.text
            else -> Q2IColors.textDim.copy(alpha = 0.6f)
        },
        modifier = Modifier
            .heightIn(min = SmallTarget)
            .selectableSurface(
                selected, shape, if (selected) Q2IColors.action else Q2IColors.surfaceRaised, enabled = enabled, role = role,
                onClick = onClick,
            )
            .padding(horizontal = Space.l, vertical = Space.m),
    )
}

/** A one-off action chip (Show as table, Select all). */
@Composable
fun ActionChip(text: String, enabled: Boolean = true, onClick: () -> Unit) =
    Choice(text, selected = false, enabled = enabled, role = Role.Button, onClick = onClick)

/** Options in a row with one selected; disabled options stay visible. */
@Composable
fun Segmented(options: List<String>, selected: Int, enabled: (Int) -> Boolean = { true }, onSelect: (Int) -> Unit) {
    Row(
        Modifier.selectableGroup().background(Q2IColors.bg, RoundedCornerShape(Radius.row)).padding(Space.xs),
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        options.forEachIndexed { i, label ->
            val on = i == selected
            val shape = RoundedCornerShape(Radius.chip)
            Box(
                Modifier.heightIn(min = SmallTarget)
                    .selectableSurface(on, shape, if (on) Q2IColors.action else Color.Transparent, enabled = enabled(i)) { onSelect(i) }
                    .padding(horizontal = Space.l, vertical = Space.s),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label, style = MaterialTheme.typography.labelMedium, maxLines = 1,
                    color = when {
                        on -> Q2IColors.onAction
                        enabled(i) -> Q2IColors.text
                        else -> Q2IColors.textDim.copy(alpha = 0.5f)
                    },
                )
            }
        }
    }
}

// ---- Badges and values ----

/** A label in a colour role. [outlined] for neutral labels (who did it, tags). */
@Composable
fun Badge(text: String, color: Color, outlined: Boolean = false) {
    val shape = RoundedCornerShape(8.dp)
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = color,
        maxLines = 1,
        modifier = (if (outlined) Modifier.border(1.dp, color.copy(alpha = 0.6f), shape) else Modifier.background(color.copy(alpha = 0.16f), shape))
            .padding(horizontal = Space.m, vertical = 6.dp),
    )
}

/** Fixed vocabulary for app state: On / Running / Deep sleep / Off. */
@Composable
fun StateBadge(app: AppInfo) = when (app.state) {
    AppState.DISABLED -> Badge("Off", Q2IColors.stateOff)
    AppState.SLEEPING -> Badge("Deep sleep", Q2IColors.stateSleep)
    AppState.NORMAL -> if (app.runningNow) Badge("Running", Q2IColors.stateOn) else Badge("On", Q2IColors.textDim, outlined = true)
}

@Composable
fun StatusBadge(text: String, color: Color, icon: ImageVector) {
    Row(
        Modifier.background(color.copy(alpha = 0.16f), RoundedCornerShape(8.dp)).padding(horizontal = Space.m, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, null, tint = color, modifier = Modifier.size(18.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = color, maxLines = 1)
    }
}

/** A headline value with a one-line label. [caption] explains an unknown value. */
@Composable
fun Tile(
    value: String,
    label: String,
    modifier: Modifier = Modifier,
    caption: String? = null,
    valueColor: Color = Q2IColors.text,
    badge: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier.clip(RoundedCornerShape(Radius.panel)).background(Q2IColors.surface).padding(horizontal = Space.l + 2.dp, vertical = Space.l).heightIn(min = 104.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(value, style = Q2IType.number, color = valueColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(label, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim, maxLines = 2)
        caption?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim) }
        badge?.let { Row(Modifier.padding(top = 6.dp)) { it() } }
    }
}

// ---- States ----

@Composable
fun Banner(icon: ImageVector, text: String, color: Color, action: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.row)).background(color.copy(alpha = 0.12f))
            .padding(horizontal = Space.l, vertical = Space.m).heightIn(min = TouchTarget - Space.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m + 2.dp),
    ) {
        Icon(icon, null, tint = color)
        Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        action?.invoke()
    }
}

/** The one read-only banner, pinned under screen titles. Hidden while Q2I can write. */
@Composable
fun ReadOnlyNotice(reason: ReadOnly?, onAction: (enableWireless: Boolean) -> Unit) {
    reason ?: return
    Box(Modifier.padding(bottom = Space.l)) {
        Banner(Icons.Filled.Lock, reason.text, Q2IColors.caution) {
            reason.actionLabel?.let { label -> SecondaryButton(label) { onAction(reason.enablesWireless) } }
        }
    }
}

/**
 * A Q2I state file can't be read, even from its backup: changes are paused. "Set aside and start fresh" renames the
 * file (never deletes it) so Q2I can start it from empty.
 */
@Composable
fun DamagedFilesNotice(files: List<String>, enabled: Boolean, onSetAside: (String) -> Unit) {
    if (files.isEmpty()) return
    Column(Modifier.padding(bottom = Space.l), verticalArrangement = Arrangement.spacedBy(Space.s)) {
        for (name in files) {
            Banner(
                Icons.Filled.Warning,
                "Q2I can't read ${stateFileText(name)}, so changes are paused. Setting it aside keeps a copy and lets Q2I start that list fresh.",
                Q2IColors.caution,
            ) {
                SecondaryButton("Set aside and start fresh", enabled = enabled) { onSetAside(name) }
            }
        }
    }
}

/** What a Q2I state file holds, in words (the file name stays out of the headline). */
fun stateFileText(name: String): String = when (name) {
    dev.q2i.core.StateStore.SNAPSHOT -> "its record of how your apps were before Q2I"
    dev.q2i.core.StateStore.APPLIED -> "its list of the changes it made"
    dev.q2i.core.StateStore.OVERRIDES -> "your per-app choices"
    dev.q2i.core.StateStore.PROFILES -> "your custom profiles"
    dev.q2i.core.UpdateStore.CONFIG -> "its update settings"
    else -> "one of its files ($name)"
}

@Composable
fun LoadingState(text: String, modifier: Modifier = Modifier) {
    Row(
        modifier.heightIn(min = TouchTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        CircularProgressIndicator(Modifier.size(22.dp), color = Q2IColors.action, strokeWidth = 2.5.dp)
        Text(text, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
    }
}

/** A profile being applied: "Applying 7 of 23…" with a bar. */
@Composable
fun ApplyingPanel(p: ApplyProgress, modifier: Modifier = Modifier) {
    Panel(modifier, accent = Q2IColors.action) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Text("Applying ${p.title}", style = MaterialTheme.typography.titleMedium)
            Text(p.text, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim)
            LinearProgressIndicator(
                progress = { p.fraction },
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                color = Q2IColors.action,
                trackColor = Q2IColors.outline,
            )
        }
    }
}

/** Empty screens are an invitation to act: say what's missing and what to do. */
@Composable
fun EmptyState(
    title: String,
    body: String? = null,
    icon: ImageVector = Icons.Filled.Info,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.panel)).border(1.dp, Q2IColors.outline, RoundedCornerShape(Radius.panel))
            .padding(Space.xl),
        horizontalArrangement = Arrangement.spacedBy(Space.l),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = Q2IColors.textDim, modifier = Modifier.size(28.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            body?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.textDim) }
        }
        action?.invoke()
    }
}

/** Wide dialogs (an app's options, game settings): as wide as the content needs up to 880 dp, never wider than the panel. */
val WideDialog: Modifier = Modifier.widthIn(max = 880.dp).padding(horizontal = Space.xl)
val WideDialogProperties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)

/**
 * Confirmation that lists exactly what changes. The confirm button carries the verb and count
 * ("Restore 12 apps"); [danger] makes it red.
 */
@Composable
fun ConfirmDialog(
    title: String,
    summary: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    lines: List<String> = emptyList(),
    danger: Boolean = false,
    dismissLabel: String = "Cancel",
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Q2IColors.surfaceRaised,
        modifier = Modifier.widthIn(max = 720.dp),
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.m)) {
                Text(summary, style = MaterialTheme.typography.bodyLarge, color = Q2IColors.text)
                if (lines.isNotEmpty()) {
                    LazyColumn(
                        Modifier.heightIn(max = 320.dp).fillMaxWidth().clip(RoundedCornerShape(Radius.row)).background(Q2IColors.bg)
                            .padding(horizontal = Space.l, vertical = Space.s),
                    ) {
                        items(lines) { Text(it, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(vertical = Space.xs)) }
                    }
                }
            }
        },
        confirmButton = {
            if (danger) DangerButton(confirmLabel) { onConfirm() } else PrimaryButton(confirmLabel) { onConfirm() }
        },
        dismissButton = { QuietButton(dismissLabel) { onDismiss() } },
    )
}

/** The dot used in option lists and state lines. */
@Composable
fun StateDot(color: Color, size: Dp = 12.dp) = Box(Modifier.size(size).background(color, CircleShape))

// ---- App icons ----

@Composable
fun AppIcon(pkg: String, size: Dp = 48.dp) {
    val context = LocalContext.current
    val px = with(LocalDensity.current) { size.roundToPx() }.coerceAtLeast(1)
    val icon by produceState(AppIcons.cached(pkg, px), pkg, px) { value = AppIcons.load(context, pkg, px) }
    val m = Modifier.size(size)
    icon?.let { Image(it, null, m) } ?: Box(m.background(Q2IColors.surfaceRaised, RoundedCornerShape(12.dp)))
}

/** Short connection status for headers. The transport lives in Settings → Details. */
fun bridgeText(b: BridgeState): Pair<String, Color> = when (b) {
    is BridgeState.Connected -> "Connected" to Q2IColors.stateOn
    BridgeState.Connecting -> "Connecting…" to Q2IColors.textDim
    BridgeState.WaitingForAllow -> "Waiting for you to tap \"Allow\"" to Q2IColors.caution
    is BridgeState.Unavailable -> "Not connected" to Q2IColors.caution
    is BridgeState.WirelessDebuggingOff -> "Connection off" to Q2IColors.caution
}

/** A small connection chip for screen title rows. */
@Composable
fun ConnectionChip(b: BridgeState) {
    val (text, color) = bridgeText(b)
    Row(
        Modifier.border(1.dp, Q2IColors.outline, RoundedCornerShape(Radius.chip)).padding(horizontal = Space.m, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        StateDot(color, 10.dp)
        Text(text, style = MaterialTheme.typography.labelMedium, color = Q2IColors.text, maxLines = 1)
    }
}

/** Removes technical detail in parentheses ("woken up (bucket 10, background allow)") from display text. */
fun plain(text: String): String = text.replace(Regex("""\s*\((bucket|standby|appops)[^)]*\)"""), "")

// ---- Icons not in material-icons-core ----

private fun materialIcon(name: String, pathData: String): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        addPath(addPathNodes(pathData), fill = SolidColor(Color.Black))
    }.build()

object Q2IIcons {
    val Folder: ImageVector by lazy { materialIcon("Folder", "M10,4H4c-1.1,0 -1.99,0.9 -1.99,2L2,18c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V8c0,-1.1 -0.9,-2 -2,-2h-8l-2,-2z") }
    val Image: ImageVector by lazy { materialIcon("Image", "M21,19V5c0,-1.1 -0.9,-2 -2,-2H5c-1.1,0 -2,0.9 -2,2v14c0,1.1 0.9,2 2,2h14c1.1,0 2,-0.9 2,-2zM8.5,13.5l2.5,3.01L14.5,12l4.5,6H5l3.5,-4.5z") }
    val Movie: ImageVector by lazy { materialIcon("Movie", "M18,4l2,4h-3l-2,-4h-2l2,4h-3l-2,-4H8l2,4H7L5,4H4c-1.1,0 -1.99,0.9 -1.99,2L2,18c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V4h-4z") }
    val Android: ImageVector by lazy { materialIcon("Android", "M17.6,9.48l1.84,-3.18c0.16,-0.31 0.04,-0.69 -0.26,-0.85c-0.29,-0.15 -0.65,-0.06 -0.83,0.22l-1.88,3.24c-2.86,-1.21 -6.08,-1.21 -8.94,0L5.65,5.67c-0.19,-0.29 -0.58,-0.38 -0.87,-0.2C4.5,5.65 4.41,6.01 4.56,6.3L6.4,9.48C3.3,11.25 1.28,14.44 1,18h22C22.72,14.44 20.7,11.25 17.6,9.48zM7,15.25c-0.69,0 -1.25,-0.56 -1.25,-1.25c0,-0.69 0.56,-1.25 1.25,-1.25S8.25,13.31 8.25,14C8.25,14.69 7.69,15.25 7,15.25zM17,15.25c-0.69,0 -1.25,-0.56 -1.25,-1.25c0,-0.69 0.56,-1.25 1.25,-1.25s1.25,0.56 1.25,1.25C18.25,14.69 17.69,15.25 17,15.25z") }
    val Description: ImageVector by lazy { materialIcon("Description", "M14,2H6c-1.1,0 -1.99,0.9 -1.99,2L4,20c0,1.1 0.89,2 1.99,2H18c1.1,0 2,-0.9 2,-2V8l-6,-6zM16,18H8v-2h8v2zM16,14H8v-2h8v2zM13,9V3.5L18.5,9H13z") }
    val Archive: ImageVector by lazy { materialIcon("Archive", "M20.54,5.23l-1.39,-1.68C18.88,3.21 18.47,3 18,3H6c-0.47,0 -0.88,0.21 -1.16,0.55L3.46,5.23C3.17,5.57 3,6.02 3,6.5V19c0,1.1 0.9,2 2,2h14c1.1,0 2,-0.9 2,-2V6.5c0,-0.48 -0.17,-0.93 -0.46,-1.27zM12,17.5L6.5,12H10v-2h4v2h3.5L12,17.5zM5.12,5l0.81,-1h12l0.94,1H5.12z") }
    val Restore: ImageVector by lazy { materialIcon("Restore", "M13,3c-4.97,0 -9,4.03 -9,9H1l3.89,3.89 0.07,0.14L9,12H6c0,-3.87 3.13,-7 7,-7s7,3.13 7,7 -3.13,7 -7,7c-1.93,0 -3.68,-0.79 -4.94,-2.06l-1.42,1.42C8.27,19.99 10.51,21 13,21c4.97,0 9,-4.03 9,-9s-4.03,-9 -9,-9z") }
    val Sort: ImageVector by lazy { materialIcon("Sort", "M3,18h6v-2H3v2zM3,6v2h18V6H3zM3,13h12v-2H3v2z") }
    val ViewList: ImageVector by lazy { materialIcon("ViewList", "M3,14h4v-4H3v4zM3,19h4v-4H3v4zM3,9h4V5H3v4zM8,14h13v-4H8v4zM8,19h13v-4H8v4zM8,5v4h13V5H8z") }
    val ContentCopy: ImageVector by lazy { materialIcon("ContentCopy", "M16,1H4c-1.1,0 -2,0.9 -2,2v14h2V3h12V1zM19,5H8c-1.1,0 -2,0.9 -2,2v14c0,1.1 0.9,2 2,2h11c1.1,0 2,-0.9 2,-2V7c0,-1.1 -0.9,-2 -2,-2zM19,21H8V7h11v14z") }
    val DriveFileMove: ImageVector by lazy { materialIcon("DriveFileMove", "M20,6h-8l-2,-2H4C2.9,4 2.01,4.9 2.01,6L2,18c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V8C22,6.9 21.1,6 20,6zM14,18v-3h-4v-4h4V8l5,5L14,18z") }
    val Storage: ImageVector by lazy { materialIcon("Storage", "M2,20h20v-4H2v4zM4,17h2v2H4v-2zM2,4v4h20V4H2zM6,7H4V5h2v2zM2,14h20v-4H2v4zM4,11h2v2H4v-2z") }
    val PushPin: ImageVector by lazy { materialIcon("PushPin", "M16,9V4l1,0c0.55,0 1,-0.45 1,-1v0c0,-0.55 -0.45,-1 -1,-1H7C6.45,2 6,2.45 6,3v0c0,0.55 0.45,1 1,1l1,0v5c0,1.66 -1.34,3 -3,3h0v2h5.97v7l1,1l1,-1v-7H19v-2h0C17.34,12 16,10.66 16,9z") }
    val MusicNote: ImageVector by lazy { materialIcon("MusicNote", "M12,3v10.55c-0.59,-0.34 -1.27,-0.55 -2,-0.55 -2.21,0 -4,1.79 -4,4s1.79,4 4,4 4,-1.79 4,-4V7h4V3h-6z") }
    val Download: ImageVector by lazy { materialIcon("Download", "M19,9h-4V3H9v6H5l7,7 7,-7zM5,18v2h14v-2H5z") }
    val Grid: ImageVector by lazy {
        materialIcon(
            "Grid",
            "M4,8h4L8,4L4,4v4zM10,20h4v-4h-4v4zM4,20h4v-4L4,16v4zM4,14h4v-4L4,10v4zM10,14h4v-4h-4v4zM16,4v4h4L20,4h-4zM10,8h4L14,4h-4v4zM16,14h4v-4h-4v4zM16,20h4v-4h-4v4z",
        )
    }
    val Tune: ImageVector by lazy {
        materialIcon(
            "Tune",
            "M3,17v2h6v-2L3,17zM3,5v2h10L13,5L3,5zM13,21v-2h8v-2h-8v-2h-2v6h2zM7,9v2L3,11v2h4v2h2L9,9L7,9zM21,13v-2L11,11v2h10zM15,9h2L17,7h4L21,5h-4L17,3h-2v6z",
        )
    }
    val History: ImageVector by lazy {
        materialIcon(
            "History",
            "M13,3c-4.97,0 -9,4.03 -9,9L1,12l3.89,3.89 0.07,0.14L9,12L6,12c0,-3.87 3.13,-7 7,-7s7,3.13 7,7 -3.13,7 -7,7c-1.93,0 -3.68,-0.79 -4.94,-2.06l-1.42,1.42C8.27,19.99 10.51,21 13,21c4.97,0 9,-4.03 9,-9s-4.03,-9 -9,-9zM12,8v5l4.28,2.54 0.72,-1.21 -3.5,-2.08L13.5,8L12,8z",
        )
    }
    val Battery: ImageVector by lazy {
        materialIcon(
            "Battery",
            "M15.67,4H14V2h-4v2H8.33C7.6,4 7,4.6 7,5.33v15.33C7,21.4 7.6,22 8.33,22h7.33c0.74,0 1.34,-0.6 1.34,-1.33V5.33C17,4.6 16.4,4 15.67,4z",
        )
    }
}

/** A setting with a switch. The whole row toggles. */
@Composable
fun SwitchRow(title: String, body: String, on: Boolean, set: (Boolean) -> Unit) = SwitchRow(title, body, on, enabled = true, set = set)

/** [SwitchRow] that can be greyed out ([enabled] false; the body says why). */
@Composable
fun SwitchRow(title: String, body: String, on: Boolean, enabled: Boolean, set: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = TouchTarget)
            .toggleableSurface(on, RoundedCornerShape(Radius.panel), Q2IColors.surface, enabled = enabled, role = Role.Switch, onValueChange = set)
            .padding(Space.xl),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.xl),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = Q2IColors.textDim)
        }
        Switch(
            on, onCheckedChange = null, enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedTrackColor = Q2IColors.action, checkedThumbColor = Q2IColors.onAction,
                uncheckedTrackColor = Q2IColors.surfaceRaised, uncheckedBorderColor = Q2IColors.outline, uncheckedThumbColor = Q2IColors.textDim,
                disabledCheckedTrackColor = Q2IColors.action.copy(alpha = 0.35f), disabledUncheckedTrackColor = Q2IColors.surfaceRaised,
            ),
        )
    }
}
