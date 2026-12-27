package app.rille.dj.ui

import android.view.HapticFeedbackConstants
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key as KeyboardKey
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.rille.dj.R
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

val Corner = RoundedCornerShape(6.dp)
val BigCorner = RoundedCornerShape(12.dp)

fun View.tick() {
    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
}

fun View.tap() {
    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
}

@Composable
private fun buzz(): (Boolean) -> Unit {
    val view = LocalView.current
    val on = LocalApp.current.settings.haptics
    return { strong -> if (on) if (strong) view.tap() else view.tick() }
}

/**
 * Fires on touch-down, not on release: a transport button that waits for the finger to leave is late.
 * [onUp] always follows, also when the gesture is taken away.
 */
fun Modifier.press(
    enabled: Boolean = true,
    label: String,
    onUp: (() -> Unit)? = null,
    onHold: (() -> Unit)? = null,
    pressed: (Boolean) -> Unit = {},
    onDown: () -> Unit,
) = this
    .semantics {
        role = Role.Button
        contentDescription = label
        if (!enabled) disabled()
        else onClick {
            onDown()
            onUp?.invoke()
            true
        }
    }
    .then(
        if (!enabled) Modifier else Modifier
            .onKeyEvent { event ->
                val ok = event.key == KeyboardKey.Enter || event.key == KeyboardKey.NumPadEnter ||
                    event.key == KeyboardKey.DirectionCenter || event.key == KeyboardKey.Spacebar
                if (!ok) return@onKeyEvent false
                when (event.type) {
                    KeyEventType.KeyDown -> if (event.nativeKeyEvent.repeatCount == 0) { pressed(true); onDown() }
                    KeyEventType.KeyUp -> { pressed(false); onUp?.invoke() }
                    else -> return@onKeyEvent false
                }
                true
            }
            .pointerInput(onHold != null) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    pressed(true)
                    var firedDown = false
                    try {
                        if (onHold == null) {
                            firedDown = true
                            onDown()
                            waitForUpOrCancellation()
                        } else {
                            // With a long press attached, wait for release or hold timeout without firing on cancel.
                            var released = false
                            val result = withTimeoutOrNull(420) {
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull false
                                    if (ch.isConsumed) return@withTimeoutOrNull false
                                    if (!ch.pressed) {
                                        released = true
                                        return@withTimeoutOrNull true
                                    }
                                    if ((ch.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                                        return@withTimeoutOrNull false
                                    }
                                }
                            }
                            when {
                                result == true && released -> {
                                    firedDown = true
                                    onDown()
                                }
                                result == null -> {
                                    firedDown = true
                                    onHold()
                                    waitForUpOrCancellation()
                                }
                            }
                        }
                    } finally {
                        pressed(false)
                        if (firedDown) onUp?.invoke()
                    }
                }
            },
    )

/** The basic key of the console. Lit in [ink] when [on]. */
@Composable
fun Key(
    label: String,
    onDown: () -> Unit,
    modifier: Modifier = Modifier,
    on: Boolean = false,
    ink: Color = Ink.text,
    enabled: Boolean = true,
    onUp: (() -> Unit)? = null,
    onHold: (() -> Unit)? = null,
    describe: String = label,
    base: Color = Ink.raised,
    content: (@Composable BoxScope.(Color) -> Unit)? = null,
) {
    var held by remember { mutableStateOf(false) }
    val feel = buzz()
    val fill = when {
        !enabled -> Ink.panel
        on -> ink
        held -> Ink.pressed
        else -> base
    }
    val mark = when {
        !enabled -> Ink.faint.copy(alpha = 0.55f)
        on -> if (ink.red * 0.3f + ink.green * 0.6f + ink.blue * 0.1f > 0.45f) Ink.lacquer else Ink.text
        else -> Ink.text
    }
    val down by rememberUpdatedState(onDown)
    val up by rememberUpdatedState(onUp)
    val hold by rememberUpdatedState(onHold)
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier
            .clip(Corner)
            .background(fill)
            .indication(interaction, PressTint)
            .focusable(enabled, interaction)
            .press(enabled, describe, onUp = { up?.invoke() }, onHold = if (onHold != null) ({ feel(true); hold?.invoke() }) else null, pressed = { held = it }) {
                feel(true)
                down()
            }
            .semantics { selected = on },
        contentAlignment = Alignment.Center,
    ) {
        if (content != null) content(mark) else Label(label, Modifier.padding(horizontal = 4.dp), Type.strong, mark, align = TextAlign.Center)
    }
}

@Composable
fun IconKey(glyph: Glyph, label: String, onDown: () -> Unit, modifier: Modifier = Modifier, on: Boolean = false, ink: Color = Ink.text, enabled: Boolean = true, size: Dp = 22.dp, base: Color = Ink.raised) =
    Key(label, onDown, modifier, on, ink, enabled, base = base) { Icon(glyph, null, tint = it, size = size) }

/** Plain icon button for bars and rows; reacts on release like any navigation element. */
@Composable
fun IconButton(glyph: Glyph, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, tint: Color = Ink.text, size: Dp = 22.dp, enabled: Boolean = true) = Box(
    modifier
        .size(48.dp)
        .clip(Corner)
        .clickable(remember { MutableInteractionSource() }, PressTint, enabled, label, Role.Button, onClick),
    contentAlignment = Alignment.Center,
) { Icon(glyph, null, tint = if (enabled) tint else Ink.faint, size = size) }

@Composable
fun TextButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, primary: Boolean = false, enabled: Boolean = true, glyph: Glyph? = null, danger: Boolean = false, confirm: Boolean = false) {
    val (armed, tap) = twice(confirm, onClick)
    val ink = when {
        !enabled -> Ink.faint
        primary -> Ink.lacquer
        danger -> Ink.red
        else -> Ink.text
    }
    Row(
        modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(Corner)
            .background(if (primary && enabled) Ink.text else Ink.raised)
            .clickable(remember { MutableInteractionSource() }, PressTint, enabled, null, Role.Button, tap)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Alignment.CenterVertically,
    ) {
        if (glyph != null) Icon(glyph, null, tint = ink, size = 18.dp)
        Label(if (armed) tr(R.string.confirm) else text, style = Type.strong, color = ink, lines = 2, align = TextAlign.Center)
    }
}

/** What cannot be undone asks for a second tap, in place and without a dialog. */
@Composable
private fun twice(confirm: Boolean, action: () -> Unit): Pair<Boolean, () -> Unit> {
    if (!confirm) return false to action
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(armed) {
        if (armed) {
            delay(3000)
            armed = false
        }
    }
    return armed to { if (armed) { armed = false; action() } else armed = true }
}

// --- turning and sliding -------------------------------------------------------------------------

private const val KNOB_TRAVEL = 150

/** Drag to turn, double tap to reset. Clicks at the centre when [centred]. */
@Composable
fun Knob(
    value: Float,
    onTurn: (Float) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    size: Dp = 46.dp,
    centred: Boolean = true,
    ink: Color = Ink.text,
    dead: Boolean = false,
    reset: Float = 0f,
    from: Float = -1f,
) {
    val feel = buzz()
    val now by rememberUpdatedState(value)
    val turn by rememberUpdatedState(onTurn)
    val interaction = remember { MutableInteractionSource() }
    Canvas(
        modifier
            .size(size)
            .clip(Corner)
            .indication(interaction, PressTint)
            .focusable(interactionSource = interaction)
            .onKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                val step = (1f - from) * 0.05f
                when (e.key) {
                    KeyboardKey.DirectionUp, KeyboardKey.DirectionRight -> { turn((now + step).coerceIn(from, 1f)); true }
                    KeyboardKey.DirectionDown, KeyboardKey.DirectionLeft -> { turn((now - step).coerceIn(from, 1f)); true }
                    KeyboardKey.Enter, KeyboardKey.DirectionCenter -> { turn(reset); feel(true); true }
                    else -> false
                }
            }
            .semantics {
                contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(value, from..1f)
                setProgress { turn(it.coerceIn(from, 1f)); true }
            }
            .pointerInput(centred, from, reset) {
                var lastTap = 0L
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val isSecondTap = down.uptimeMillis - lastTap < 300
                    var moved = false
                    var raw = now
                    val travel = KNOB_TRAVEL * density
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            if (!moved) {
                                if (isSecondTap) {
                                    turn(reset)
                                    feel(true)
                                    lastTap = 0L
                                } else {
                                    lastTap = change.uptimeMillis
                                }
                            } else {
                                lastTap = 0L
                            }
                            break
                        }
                        val d = change.positionChange()
                        if (d == Offset.Zero) continue
                        change.consume()
                        if (abs(change.position.y - down.position.y) + abs(change.position.x - down.position.x) > 10 * density) moved = true
                        raw = (raw + (d.x * 0.5f - d.y) / travel * (1f - from)).coerceIn(from, 1f)
                        val shown = if (centred && abs(raw) < 0.045f) 0f else raw
                        if (shown != now) {
                            if (centred && (shown == 0f || now < 0 != shown < 0) || shown == from || shown == 1f) feel(false)
                            turn(shown)
                        }
                    }
                }
            },
    ) {
        val w = this.size.minDimension
        val sw = w * 0.085f
        val r = w / 2 - sw / 2
        val t = (value - from) / (1f - from)
        val c = if (dead) Ink.faint else ink
        val arc = Offset(center.x - r, center.y - r)
        drawArc(Ink.line, 135f, 270f, false, arc, Size(r * 2, r * 2), style = Stroke(sw))
        if (centred) drawArc(c, 270f, (t - 0.5f) * 270f, false, arc, Size(r * 2, r * 2), style = Stroke(sw))
        else drawArc(c, 135f, t * 270f, false, arc, Size(r * 2, r * 2), style = Stroke(sw))
        drawCircle(Ink.raised, r - sw * 1.4f)
        val a = (135f + t * 270f) * PI.toFloat() / 180f
        val inner = r * 0.28f
        val outer = r - sw * 1.4f
        drawLine(c, center + Offset(cos(a) * inner, sin(a) * inner), center + Offset(cos(a) * outer, sin(a) * outer), w * 0.07f)
    }
}

/** Vertical fader. Moves with the finger from where it is, so a touch never makes it jump. */
@Composable
fun Fader(
    value: Float,
    onMove: (Float) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    ink: Color = Ink.text,
    /** -1..1 with a detent at 0 instead of 0..1. */
    centred: Boolean = false,
    level: (() -> Float)? = null,
    capHeight: Dp = 26.dp,
    reset: Float? = null,
    fine: Boolean = false,
) {
    val feel = buzz()
    val now by rememberUpdatedState(value)
    val move by rememberUpdatedState(onMove)
    val low = if (centred) -1f else 0f
    val clock = LocalApp.current.console.clock
    val interaction = remember { MutableInteractionSource() }
    Canvas(
        modifier
            .clip(Corner)
            .indication(interaction, PressTint)
            .focusable(interactionSource = interaction)
            .onKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                val step = (1f - low) * if (fine) 0.01f else 0.05f
                when (e.key) {
                    KeyboardKey.DirectionUp -> { move((now + step).coerceIn(low, 1f)); true }
                    KeyboardKey.DirectionDown -> { move((now - step).coerceIn(low, 1f)); true }
                    KeyboardKey.Enter, KeyboardKey.DirectionCenter -> if (reset != null) { move(reset); feel(true); true } else false
                    else -> false
                }
            }
            .semantics {
                contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(value, low..1f)
                setProgress { move(it.coerceIn(low, 1f)); true }
            }
            .pointerInput(centred, fine, reset, capHeight) {
                var lastTap = 0L
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val isSecondTap = reset != null && down.uptimeMillis - lastTap < 300
                    var moved = false
                    var raw = now
                    val travel = (size.height - capHeight.toPx()).coerceAtLeast(1f) * if (fine) 1.6f else 1f
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            if (!moved && reset != null) {
                                if (isSecondTap) {
                                    move(reset)
                                    feel(true)
                                    lastTap = 0L
                                } else {
                                    lastTap = change.uptimeMillis
                                }
                            } else {
                                lastTap = 0L
                            }
                            break
                        }
                        val d = change.positionChange().y
                        if (d == 0f) continue
                        change.consume()
                        if (abs(change.position.y - down.position.y) > 10 * density) moved = true
                        raw = (raw - d / travel * (1f - low)).coerceIn(low, 1f)
                        val shown = if (centred && abs(raw) < 0.03f) 0f else raw
                        if (shown != now) {
                            if (centred && shown == 0f || shown == low || shown == 1f) feel(false)
                            move(shown)
                        }
                    }
                }
            },
    ) {
        val cap = capHeight.toPx()
        val x = size.width / 2
        val top = cap / 2
        val run = size.height - cap
        val y = top + run * (1 - (value - low) / (1f - low))
        val slot = 4.dp.toPx()
        drawRoundRect(Ink.well, Offset(x - slot / 2, top), Size(slot, run), CornerRadius(slot / 2))
        val marks = if (centred) 8 else 6
        for (i in 0..marks) {
            val my = top + run * i / marks
            val half = if (centred && i == marks / 2 || i == 0 || i == marks) 10.dp.toPx() else 6.dp.toPx()
            if (half * 2 < size.width) {
                drawLine(Ink.line, Offset(x - half, my), Offset(x - slot, my), 1.dp.toPx())
                drawLine(Ink.line, Offset(x + slot, my), Offset(x + half, my), 1.dp.toPx())
            }
        }
        if (level != null) {
            clock.longValue
            val l = level().coerceIn(0f, 1f)
            if (l > 0.001f) drawRoundRect(ink, Offset(x - slot / 2, top + run * (1 - l)), Size(slot, run * l), CornerRadius(slot / 2))
        } else if (centred) {
            val mid = top + run / 2
            drawRect(ink, Offset(x - slot / 2, minOf(mid, y)), Size(slot, abs(y - mid)))
        }
        val cw = minOf(size.width, 40.dp.toPx())
        drawRoundRect(Ink.pressed, Offset(x - cw / 2, y - cap / 2), Size(cw, cap), CornerRadius(4.dp.toPx()))
        drawRect(ink, Offset(x - cw / 2, y - 1.dp.toPx()), Size(cw, 2.dp.toPx()))
    }
}

@Composable
fun Crossfader(value: Float, onMove: (Float) -> Unit, label: String, left: Color, right: Color, modifier: Modifier = Modifier) {
    val feel = buzz()
    val now by rememberUpdatedState(value)
    val move by rememberUpdatedState(onMove)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val dir = if (rtl) -1f else 1f
    val interaction = remember { MutableInteractionSource() }
    Canvas(
        modifier
            .clip(Corner)
            .indication(interaction, PressTint)
            .focusable(interactionSource = interaction)
            .onKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (e.key) {
                    KeyboardKey.DirectionLeft -> { move((now - 0.1f * dir).coerceIn(-1f, 1f)); true }
                    KeyboardKey.DirectionRight -> { move((now + 0.1f * dir).coerceIn(-1f, 1f)); true }
                    KeyboardKey.Enter, KeyboardKey.DirectionCenter -> { move(0f); feel(true); true }
                    else -> false
                }
            }
            .semantics {
                contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(value, -1f..1f)
                setProgress { move(it.coerceIn(-1f, 1f)); true }
            }
            .pointerInput(rtl) {
                var lastTap = 0L
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val isSecondTap = down.uptimeMillis - lastTap < 280
                    var moved = false
                    var raw = now
                    val travel = (size.width - 46 * density).coerceAtLeast(1f)
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            if (!moved) {
                                if (isSecondTap) {
                                    move(0f)
                                    feel(true)
                                    lastTap = 0L
                                } else {
                                    lastTap = change.uptimeMillis
                                }
                            } else {
                                lastTap = 0L
                            }
                            break
                        }
                        val d = change.positionChange().x
                        if (d == 0f) continue
                        change.consume()
                        if (abs(change.position.x - down.position.x) > 10 * density) moved = true
                        raw = (raw + d * dir / travel * 2).coerceIn(-1f, 1f)
                        val shown = if (abs(raw) < 0.025f) 0f else raw
                        if (shown != now) {
                            if (shown == 0f || shown == -1f || shown == 1f) feel(false)
                            move(shown)
                        }
                    }
                }
            },
    ) {
        val cap = 38.dp.toPx()
        val y = size.height / 2
        val run = (size.width - cap).coerceAtLeast(1f)
        val visual = value * dir
        val visualLeft = if (rtl) right else left
        val visualRight = if (rtl) left else right
        val x = cap / 2 + run * (visual + 1) / 2
        val slot = 4.dp.toPx()
        drawRoundRect(Ink.well, Offset(cap / 2, y - slot / 2), Size(run, slot), CornerRadius(slot / 2))
        // How much of each side is left, in its own colour.
        val a = ((1 - visual) / 2).coerceIn(0f, 1f)
        drawRect(visualLeft.copy(alpha = 0.25f + 0.75f * a), Offset(cap / 2, y - slot / 2), Size((x - cap / 2).coerceAtLeast(0f), slot))
        drawRect(visualRight.copy(alpha = 1f - 0.75f * a), Offset(x, y - slot / 2), Size((cap / 2 + run - x).coerceAtLeast(0f), slot))
        for (i in 0..8) {
            val mx = cap / 2 + run * i / 8
            val half = if (i % 4 == 0) 11.dp.toPx() else 7.dp.toPx()
            drawLine(Ink.line, Offset(mx, y - half), Offset(mx, y - slot * 1.4f), 1.dp.toPx())
            drawLine(Ink.line, Offset(mx, y + slot * 1.4f), Offset(mx, y + half), 1.dp.toPx())
        }
        val ch = minOf(size.height, 36.dp.toPx())
        drawRoundRect(Ink.pressed, Offset(x - cap / 2, y - ch / 2), Size(cap, ch), CornerRadius(4.dp.toPx()))
        drawRect(Ink.text, Offset(x - 1.dp.toPx(), y - ch / 2), Size(2.dp.toPx(), ch))
    }
}

/** Plain horizontal slider for settings and sheets. */
@Composable
fun Slider(value: Float, onMove: (Float) -> Unit, label: String, modifier: Modifier = Modifier) {
    val now by rememberUpdatedState(value)
    val move by rememberUpdatedState(onMove)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val interaction = remember { MutableInteractionSource() }
    Canvas(
        modifier
            .height(48.dp)
            .clip(Corner)
            .indication(interaction, PressTint)
            .focusable(interactionSource = interaction)
            .onKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                val dir = if (rtl) -1f else 1f
                when (e.key) {
                    KeyboardKey.DirectionLeft -> { move((now - 0.05f * dir).coerceIn(0f, 1f)); true }
                    KeyboardKey.DirectionRight -> { move((now + 0.05f * dir).coerceIn(0f, 1f)); true }
                    else -> false
                }
            }
            .semantics {
                contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(value, 0f..1f)
                setProgress { move(it.coerceIn(0f, 1f)); true }
            }
            .pointerInput(rtl) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    fun at(x: Float): Float {
                        val span = size.width - 24 * density
                        if (span <= 0f) return now
                        val t = ((x - 12 * density) / span).coerceIn(0f, 1f)
                        return if (rtl) 1f - t else t
                    }
                    val slop = viewConfiguration.touchSlop
                    var mine = false
                    // A finger going up or down is scrolling the page, not setting a value.
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                        val d = change.position - down.position
                        if (!mine) {
                            if (!change.pressed) {
                                if (change.isConsumed || d.getDistance() > slop) return@awaitEachGesture
                                move(at(change.position.x))
                                break
                            }
                            if (abs(d.y) > slop * 0.7f && abs(d.y) > abs(d.x)) return@awaitEachGesture
                            mine = abs(d.x) > slop * 0.4f
                        }
                        if (!change.pressed) break
                        if (mine) {
                            change.consume()
                            move(at(change.position.x))
                        }
                    }
                }
            },
    ) {
        val pad = 12.dp.toPx()
        val span = (size.width - pad * 2).coerceAtLeast(0f)
        val y = size.height / 2
        val v = value.coerceIn(0f, 1f)
        val visual = if (rtl) 1f - v else v
        val x = pad + span * visual
        drawLine(Ink.line, Offset(pad, y), Offset(pad + span, y), 4.dp.toPx(), StrokeCap.Round)
        drawLine(Ink.text, Offset(if (rtl) pad + span else pad, y), Offset(x, y), 4.dp.toPx(), StrokeCap.Round)
        drawRoundRect(Ink.text, Offset(x - 5.dp.toPx(), y - 11.dp.toPx()), Size(10.dp.toPx(), 22.dp.toPx()), CornerRadius(3.dp.toPx()))
    }
}

@Composable
fun Switch(on: Boolean, onChange: (Boolean) -> Unit, label: String, modifier: Modifier = Modifier) {
    val t by animateFloatAsState(if (on) 1f else 0f, tween(140), label = "switch")
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Canvas(
        modifier
            .size(52.dp, 48.dp)
            .clip(Corner)
            .toggleable(value = on, interactionSource = remember { MutableInteractionSource() }, indication = PressTint, role = Role.Switch, onValueChange = onChange)
            .semantics { contentDescription = label },
    ) {
        val w = 44.dp.toPx()
        val h = 24.dp.toPx()
        val o = Offset((size.width - w) / 2, (size.height - h) / 2)
        drawRoundRect(if (on) Ink.text else Ink.raised, o, Size(w, h), CornerRadius(6.dp.toPx()))
        val k = h - 6.dp.toPx()
        val pos = if (rtl) 1f - t else t
        drawRoundRect(if (on) Ink.lacquer else Ink.soft, Offset(o.x + 3.dp.toPx() + (w - k - 6.dp.toPx()) * pos, o.y + 3.dp.toPx()), Size(k, k), CornerRadius(4.dp.toPx()))
    }
}

/** A row of mutually exclusive choices. */
@Composable
fun <T> Choices(options: List<T>, chosen: T, onChoose: (T) -> Unit, name: @Composable (T) -> String, modifier: Modifier = Modifier, height: Dp = 48.dp) = Row(
    modifier
        .height(height)
        .clip(Corner)
        .background(Ink.panel),
) {
    for (o in options) {
        val on = o == chosen
        val text = name(o)
        Box(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .padding(2.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(if (on) Ink.text else Color.Transparent)
                .clickable(remember { MutableInteractionSource() }, PressTint, true, text, Role.Tab) { onChoose(o) }
                .semantics { selected = on },
            contentAlignment = Alignment.Center,
        ) { Snug(text, Modifier.padding(horizontal = 3.dp), Type.label, if (on) Ink.lacquer else Ink.soft) }
    }
}

// --- text entry ----------------------------------------------------------------------------------

@Composable
fun Field(
    value: String,
    onChange: (String) -> Unit,
    hint: String,
    modifier: Modifier = Modifier,
    glyph: Glyph? = null,
    keyboard: KeyboardType = KeyboardType.Text,
    action: ImeAction = ImeAction.Done,
    onAction: () -> Unit = {},
    focus: Boolean = false,
    height: Dp = 48.dp,
) {
    val requester = remember { FocusRequester() }
    LaunchedEffect(focus) { if (focus) runCatching { requester.requestFocus() } }
    BasicTextField(
        value, onChange, modifier.focusRequester(requester),
        textStyle = Type.body, singleLine = true, cursorBrush = SolidColor(Ink.text),
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = action),
        keyboardActions = KeyboardActions { onAction() },
        decorationBox = { inner ->
            Row(
                Modifier
                    .height(height)
                    .clip(Corner)
                    .background(Ink.panel)
                    .padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (glyph != null) {
                    Icon(glyph, null, tint = Ink.soft, size = 20.dp)
                    Spacer(Modifier.width(10.dp))
                }
                Box(Modifier.weight(1f), Alignment.CenterStart) {
                    if (value.isEmpty()) Label(hint, style = Type.body, color = Ink.faint)
                    inner()
                }
                if (value.isNotEmpty()) IconButton(Icons.close, tr(R.string.clear), { onChange("") }, tint = Ink.soft, size = 16.dp) else Spacer(Modifier.width(12.dp))
            }
        },
    )
}

// --- sheets --------------------------------------------------------------------------------------

/** A box that knows its size, also when only the density changes: unfolding a phone, or "display size" in settings. */
@Composable
fun Sized(modifier: Modifier = Modifier, content: @Composable BoxScope.(maxWidth: Dp, maxHeight: Dp) -> Unit) = BoxWithConstraints(modifier) {
    val c = constraints
    val d = LocalDensity.current
    content(with(d) { c.maxWidth.toDp() }, with(d) { c.maxHeight.toDp() })
}

/** One open sheet. The caller keeps its state; the host at the root of the window draws it. */
class SheetEntry {
    var onClose by mutableStateOf({})
    var title by mutableStateOf<String?>(null)
    var content by mutableStateOf<@Composable ColumnScope.() -> Unit>({})
}

val LocalSheets = staticCompositionLocalOf { mutableStateListOf<SheetEntry>() }

/** Slides up from the bottom, above everything else. Drawn in the app's own window: no dialog to wait for. */
@Composable
fun Sheet(onClose: () -> Unit, title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val open = LocalSheets.current
    val me = remember { SheetEntry().also { it.onClose = onClose; it.title = title; it.content = content } }
    val currentClose by rememberUpdatedState(onClose)
    val currentContent by rememberUpdatedState(content)
    SideEffect {
        me.title = title
        me.onClose = currentClose
        me.content = currentContent
    }
    DisposableEffect(open) {
        open += me
        onDispose { open -= me }
    }
}

@Composable
fun SheetHost(content: @Composable () -> Unit) {
    val open = remember { mutableStateListOf<SheetEntry>() }
    CompositionLocalProvider(LocalSheets provides open) {
        Box(Modifier.fillMaxSize()) {
            val blocked = open.isNotEmpty()
            Box(
                Modifier.fillMaxSize()
                    .focusProperties { canFocus = !blocked }
                    .then(if (blocked) Modifier.clearAndSetSemantics { } else Modifier),
            ) { content() }
            for (s in open) key(s) { SheetFrame(s) }
        }
        BackHandler(open.isNotEmpty()) { open.lastOrNull()?.onClose?.invoke() }
    }
}

@Composable
private fun SheetFrame(s: SheetEntry) {
    val shown = remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown.value = true }
    val t = animateFloatAsState(if (shown.value) 1f else 0f, tween(170), label = "sheet")
    Box(
        Modifier
            .fillMaxSize()
            .drawBehind { drawRect(Color.Black.copy(alpha = 0.6f * t.value)) }
            .pointerInput(Unit) { detectTapGestures { s.onClose() } }
            .windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .padding(8.dp)
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .graphicsLayer {
                    alpha = t.value
                    translationY = 28.dp.toPx() * (1 - t.value)
                }
                .clip(BigCorner)
                .background(Ink.panel)
                .border(1.dp, Ink.line, BigCorner)
                .pointerInput(Unit) { detectTapGestures { } }
                .semantics { s.title?.let { paneTitle = it } },
        ) {
            val title = s.title
            if (title != null) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 6.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Label(title, Modifier.weight(1f), Type.heading, lines = 2)
                    IconButton(Icons.close, tr(R.string.close), s.onClose, tint = Ink.soft, size = 18.dp)
                }
            }
            Column(
                Modifier
                    .heightIn(max = 640.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 12.dp, top = if (title == null) 12.dp else 0.dp),
            ) { s.content(this) }
        }
    }
}

@Composable
fun SheetRow(text: String, onClick: () -> Unit, glyph: Glyph? = null, detail: String? = null, danger: Boolean = false, enabled: Boolean = true, trailing: (@Composable RowScope.() -> Unit)? = null) {
    val (armed, tap) = twice(danger, onClick)
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .background(if (armed) Ink.red else Color.Transparent)
            .clickable(remember { MutableInteractionSource() }, PressTint, enabled, null, Role.Button, tap)
            .padding(horizontal = 20.dp, vertical = 8.dp),
        Arrangement.spacedBy(16.dp), Alignment.CenterVertically,
    ) {
        val c = if (!enabled) Ink.faint else if (armed) Ink.lacquer else if (danger) Ink.red else Ink.text
        if (glyph != null) Icon(glyph, null, tint = c, size = 20.dp)
        Column(Modifier.weight(1f)) {
            Label(text, style = Type.body, color = c, lines = 2)
            val note = if (armed) tr(R.string.confirm) else detail
            if (note != null) Label(note, style = Type.small, color = if (armed) Ink.lacquer else Ink.faint, lines = 3)
        }
        trailing?.invoke(this)
    }
}

@Composable
fun Rule(modifier: Modifier = Modifier) = Box(modifier.fillMaxWidth().height(1.dp).background(Ink.line))

/** What a list shows when it has nothing: what happened and the one thing to do about it. */
@Composable
fun Empty(title: String, detail: String, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) = Column(
    modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 28.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally,
) {
    Label(title, style = Type.heading, lines = 2, align = TextAlign.Center)
    Label(detail, Modifier.widthIn(max = 420.dp), Type.body, Ink.soft, lines = 6, align = TextAlign.Center)
    if (action != null) {
        Spacer(Modifier.height(4.dp))
        action()
    }
}

/** Indeterminate bar for anything that takes a moment. */
@Composable
fun Busy(modifier: Modifier = Modifier) {
    val clock = rememberInfiniteTransition(label = "busy")
    val t = clock.animateFloat(0f, 1f, infiniteRepeatable(tween(1100)), label = "busy")
    Canvas(modifier.fillMaxWidth().height(2.dp)) {
        val w = size.width * 0.3f
        drawRect(Ink.soft, Offset((size.width + w) * t.value - w, 0f), Size(w, size.height))
    }
}
