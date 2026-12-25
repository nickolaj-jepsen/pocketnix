package dev.nickolaj.pocketnix.coreui

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import dev.nickolaj.pocketnix.agent.ExtraKey
import dev.nickolaj.pocketnix.agent.GuestConfig
import dev.nickolaj.pocketnix.core.guard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Used until the agent sends the module's rows; the module's `terminal.extraKeys` default, copied. */
val defaultExtraKeys = listOf(
    listOf(ExtraKey("ESC", null, null), ExtraKey("CTRL", null, null), ExtraKey("ALT", null, null), ExtraKey("TAB", null, null), ExtraKey(ExtraKeys.ARROWS, null, null), ExtraKey("/", "\\", null), ExtraKey("-", "|", null)),
    listOf(ExtraKey("HOME", null, null), ExtraKey("END", null, null), ExtraKey("PGUP", null, null), ExtraKey("PGDN", null, null), ExtraKey("DEL", null, null), ExtraKey("~", null, null), ExtraKey("_", null, null))
)

/** The module's rows, or [defaultExtraKeys] while it has declared none. */
fun extraKeyRows(config: GuestConfig?): List<List<ExtraKey>> = config?.extraKeys?.takeIf { it.isNotEmpty() } ?: defaultExtraKeys

private const val REPEAT_DELAY_MS = 400L
private const val REPEAT_INTERVAL_MS = 50L

// A touch on the arrows key this soon after its open pad was dismissed is the tap that dismissed it.
private const val PAD_REOPEN_GUARD_MS = 300L

private val ENTER_ACCENT = Color(0xff7ea6ff)

private val PAD_KEY_WIDTH = 46.dp
private val PAD_KEY_HEIGHT = 40.dp
private val PAD_GAP = 6.dp
private val PAD_PADDING = 9.dp

// Between the pad and the top of the arrows key.
private val PAD_LIFT = 24.dp

/** The colour of the extra keys' pills on a screen that has one for them; null to darken what they stand on. */
val LocalExtraKeysPill = staticCompositionLocalOf<Color?> { null }

/** Colours derived from the content colour and the background the bar sits on, so they follow any theme. */
private class BarColors(val content: Color, background: Color, pill: Color?) {
    val pill = pill ?: Color.Black.copy(alpha = 0.3f).compositeOver(background)
    val outline = content.copy(alpha = 0.08f)
    val panel = content.copy(alpha = 0.04f).compositeOver(background)
    val pressed = content.copy(alpha = 0.15f)
}

/**
 * The extra keys, one module row to a page of a swipeable pill, beside a pill
 * of Enter, the phone keyboard and the composer. Tap a key, swipe up for its
 * popup, hold to repeat, slide off to cancel; [ExtraKeys.ARROWS] opens the
 * arrow pad. [background] is what the bar is drawn over.
 */
@Composable
fun ExtraKeysBar(
    rows: List<List<ExtraKey>>,
    modifiers: Modifiers,
    onKey: (String) -> Unit,
    onKeyboard: () -> Unit,
    onCompose: (() -> Unit)? = null,
    background: Color = MaterialTheme.colorScheme.background
) {
    val content = LocalContentColor.current
    val pill = LocalExtraKeysPill.current
    val colors = remember(content, background, pill) { BarColors(content, background, pill) }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).height(48.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        KeysPill(rows, modifiers, onKey, colors, Modifier.weight(1f).fillMaxHeight())
        ActionsPill(onKey, onKeyboard, onCompose, colors, Modifier.fillMaxHeight())
    }
}

private fun Modifier.pill(colors: BarColors) = clip(CircleShape).background(colors.pill).border(1.dp, colors.outline, CircleShape)

@Composable
private fun KeysPill(rows: List<List<ExtraKey>>, modifiers: Modifiers, onKey: (String) -> Unit, colors: BarColors, modifier: Modifier) {
    val pager = rememberPagerState { rows.size }
    Box(modifier.pill(colors)) {
        HorizontalPager(pager, Modifier.fillMaxSize()) { page ->
            Row(Modifier.fillMaxSize().padding(horizontal = 6.dp)) {
                // A live config push can shrink the rows under a page still shown.
                for (key in rows.getOrNull(page).orEmpty()) {
                    // Wider labels get more of the row, so "ctrl" fits where "/" needs little; a popup's hint takes one more.
                    val chars = if (ExtraKeys.isArrows(key.key)) 3 else (key.label ?: ExtraKeys.label(key.key)).length + (if (key.popup != null) 1 else 0)
                    val cell = Modifier.weight(chars.coerceIn(1, 5) + 1f).fillMaxHeight()
                    if (ExtraKeys.isArrows(key.key)) ArrowsKey(onKey, colors, cell) else TextKey(key, modifiers, onKey, colors, cell)
                }
            }
        }
        if (rows.size > 1) {
            Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                repeat(rows.size) {
                    Box(Modifier.size(4.dp).background(colors.content.copy(alpha = if (it == pager.currentPage) 0.9f else 0.25f), CircleShape))
                }
            }
        }
    }
}

/** Sends [key] every [REPEAT_INTERVAL_MS] once it has been held [REPEAT_DELAY_MS]; [onStart] runs at the first repeat. */
private fun CoroutineScope.repeatKey(key: String, onKey: (String) -> Unit, onStart: () -> Unit = {}): Job = launch {
    delay(REPEAT_DELAY_MS)
    onStart()
    while (true) {
        onKey(key)
        delay(REPEAT_INTERVAL_MS)
    }
}

@Composable
private fun TextKey(key: ExtraKey, modifiers: Modifiers, onKey: (String) -> Unit, colors: BarColors, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val action = remember(key.key) { ExtraKeys.action(key.key) }
    val states by modifiers.states.collectAsState()
    val mod = (action as? KeyAction.Toggle)?.modifier
    val modState = mod?.let(states::get)
    val fill = when (modState) {
        Modifiers.State.ONCE, Modifiers.State.HELD -> colors.content.copy(alpha = 0.18f)
        Modifiers.State.LOCKED -> colors.content.copy(alpha = 0.35f)
        else -> Color.Transparent
    }
    Box(
        modifier
            .padding(horizontal = 1.dp, vertical = 8.dp)
            .background(fill, RoundedCornerShape(8.dp))
            // The gestures are raw pointer input, which a screen reader can't trigger.
            .semantics {
                role = Role.Button
                contentDescription = key.label ?: ExtraKeys.spoken(key.key)
                when (modState) {
                    Modifiers.State.ONCE -> stateDescription = "On for the next key"
                    Modifiers.State.LOCKED -> stateDescription = "Locked on"
                    else -> {}
                }
                onClick {
                    onKey(key.key)
                    true
                }
                key.popup?.let { popup ->
                    customActions = listOf(
                        CustomAccessibilityAction(ExtraKeys.spoken(popup)) {
                            onKey(popup)
                            true
                        }
                    )
                }
            }
            .pointerInput(key) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    // A small key is touched past its edges too, from where a finger may still roll.
                    val slop = viewConfiguration.touchSlop
                    val touch = KeyTouch(
                        width = size.width.toFloat(),
                        height = size.height.toFloat(),
                        downY = down.position.y,
                        popup = key.popup != null,
                        swipe = 24.dp.toPx(),
                        slackX = extendedTouchPadding.width + slop,
                        slackY = extendedTouchPadding.height + slop
                    )
                    // Holding a key repeats it, and a modifier applies to the keys typed meanwhile, as on a hardware keyboard.
                    val repeat = if (mod == null) scope.repeatKey(key.key, onKey, touch::repeated) else null
                    var typed = false
                    mod?.let { modifiers.hold(it, Modifiers.Holder.TOUCH) }
                    // The gesture is cancelled when the key changes under the finger (a live config push).
                    try {
                        while (true) {
                            // The final pass sees the pager's consumption of a sideways swipe, which is no key press.
                            val change = awaitPointerEvent(PointerEventPass.Final).changes.firstOrNull { it.id == down.id } ?: break
                            if (change.isConsumed) touch.cancel() else touch.moved(change.position.x, change.position.y)
                            if (!touch.holds) repeat?.cancel()
                            if (change.isConsumed || !change.pressed) break
                        }
                    } finally {
                        repeat?.cancel()
                        typed = mod != null && !modifiers.letGo(mod, Modifiers.Holder.TOUCH)
                    }
                    when (if (typed) null else touch.lifted()) {
                        KeyTouch.Key.ITSELF -> onKey(key.key)
                        KeyTouch.Key.POPUP -> key.popup?.let(onKey)
                        null -> {}
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Text(key.label ?: ExtraKeys.label(key.key), color = colors.content, fontSize = 14.sp, fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false)
        key.popup?.let {
            Text(
                ExtraKeys.label(it),
                color = colors.content.copy(alpha = 0.5f),
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.align(Alignment.TopEnd).padding(end = 2.dp)
            )
        }
    }
}

private enum class Pad { CLOSED, HELD, OPEN }

/**
 * Where the pad's keys are, relative to the arrows key: [origin] is the pad's
 * top left, which the popup's positioning sets, as it keeps the pad on screen.
 */
private class PadGeometry {
    var origin: IntOffset? = null

    /** The arrow key named at [position] in the arrows key's own coordinates, or null; each takes half the gap around it. */
    fun keyAt(position: Offset, density: Density): String? {
        val o = origin ?: return null
        with(density) {
            val w = PAD_KEY_WIDTH.toPx()
            val h = PAD_KEY_HEIGHT.toPx()
            val gap = PAD_GAP.toPx()
            val inset = PAD_PADDING.toPx()
            val x = position.x - o.x - inset
            val y = position.y - o.y - inset
            val col = ((x + gap / 2) / (w + gap)).toInt().takeIf { x > -gap / 2 && it in 0..2 } ?: return null
            return when {
                y > -gap / 2 && y < h + gap / 2 -> if (col == 1) "UP" else null
                y >= h + gap / 2 && y < 2 * h + gap * 1.5f -> listOf("LEFT", "DOWN", "RIGHT")[col]
                else -> null
            }
        }
    }
}

/**
 * Pressing shows the arrow pad above the key: slide onto an arrow to press it
 * (held, it repeats) and let go to close the pad. A tap leaves the pad open for
 * tapping until a touch elsewhere.
 */
@Composable
private fun ArrowsKey(onKey: (String) -> Unit, colors: BarColors, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    var pad by remember { mutableStateOf(Pad.CLOSED) }
    var hot by remember { mutableStateOf<String?>(null) }
    var dismissedAt by remember { mutableLongStateOf(0L) }
    val geometry = remember { PadGeometry() }
    Box(
        modifier
            .semantics {
                role = Role.Button
                contentDescription = "Arrows"
                onClick {
                    pad = Pad.OPEN
                    true
                }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    // Consumed throughout, so the pager doesn't take a slide to the side arrows as a swipe.
                    val down = awaitFirstDown()
                    down.consume()
                    if (pad == Pad.OPEN || SystemClock.uptimeMillis() - dismissedAt < PAD_REOPEN_GUARD_MS) {
                        pad = Pad.CLOSED
                        waitForUpOrCancellation()?.consume()
                        return@awaitEachGesture
                    }
                    pad = Pad.HELD
                    var used = false
                    var repeat: Job? = null
                    try {
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            change.consume()
                            if (!change.pressed) break
                            val over = geometry.keyAt(change.position, this)
                            if (over != hot) {
                                repeat?.cancel()
                                hot = over
                                if (over != null) {
                                    used = true
                                    onKey(over)
                                    repeat = scope.repeatKey(over, onKey)
                                }
                            }
                        }
                    } finally {
                        repeat?.cancel()
                        hot = null
                    }
                    pad = if (used) Pad.CLOSED else Pad.OPEN
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(20.dp)) { arrowsGlyph(colors.content) }
        if (pad != Pad.CLOSED) {
            val lift = with(LocalDensity.current) { PAD_LIFT.roundToPx() }
            Popup(
                popupPositionProvider = remember(geometry, lift) { PadPosition(geometry, lift) },
                onDismissRequest = {
                    if (pad == Pad.OPEN) {
                        pad = Pad.CLOSED
                        dismissedAt = SystemClock.uptimeMillis()
                    }
                },
                // Not focusable: the phone keyboard keeps the terminal's focus.
                properties = PopupProperties(focusable = false)
            ) {
                ArrowPad(hot, onKey, colors)
            }
        }
    }
}

/** Centres the pad above the arrows key, inside the window, and tells [geometry] where it went. */
private class PadPosition(private val geometry: PadGeometry, private val lift: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val x = (anchorBounds.center.x - popupContentSize.width / 2).coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
        val y = (anchorBounds.top - lift - popupContentSize.height).coerceAtLeast(0)
        geometry.origin = IntOffset(x - anchorBounds.left, y - anchorBounds.top)
        return IntOffset(x, y)
    }
}

@Composable
private fun ArrowPad(hot: String?, onKey: (String) -> Unit, colors: BarColors) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.shadow(8.dp, shape).background(colors.panel, shape).padding(PAD_PADDING),
        verticalArrangement = Arrangement.spacedBy(PAD_GAP),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        PadKey("UP", 0f, hot, onKey, colors)
        Row(horizontalArrangement = Arrangement.spacedBy(PAD_GAP)) {
            PadKey("LEFT", 270f, hot, onKey, colors)
            PadKey("DOWN", 180f, hot, onKey, colors)
            PadKey("RIGHT", 90f, hot, onKey, colors)
        }
    }
}

/** One arrow of the open pad: a touch presses it, holding repeats it. */
@Composable
private fun PadKey(key: String, degrees: Float, hot: String?, onKey: (String) -> Unit, colors: BarColors) {
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier
            .size(PAD_KEY_WIDTH, PAD_KEY_HEIGHT)
            .background(colors.pill, shape)
            .background(if (pressed || hot == key) colors.pressed else Color.Transparent, shape)
            .semantics {
                role = Role.Button
                contentDescription = ExtraKeys.spoken(key)
                onClick {
                    onKey(key)
                    true
                }
            }
            .pointerInput(key) {
                awaitEachGesture {
                    awaitFirstDown().consume()
                    pressed = true
                    onKey(key)
                    val repeat = scope.repeatKey(key, onKey)
                    try {
                        waitForUpOrCancellation()?.consume()
                    } finally {
                        repeat.cancel()
                        pressed = false
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(22.dp)) { chevronGlyph(colors.content, degrees) }
    }
}

@Composable
private fun ActionsPill(onKey: (String) -> Unit, onKeyboard: () -> Unit, onCompose: (() -> Unit)?, colors: BarColors, modifier: Modifier) {
    Row(modifier.pill(colors).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        ActionButton("Enter", { onKey("ENTER") }) { Canvas(Modifier.size(24.dp)) { enterGlyph(ENTER_ACCENT) } }
        Divider(colors)
        ActionButton("Keyboard", onKeyboard) { Canvas(Modifier.size(24.dp)) { keyboardGlyph(colors.content, colors.pill) } }
        if (onCompose != null) {
            Divider(colors)
            ActionButton("Compose", onCompose) { Canvas(Modifier.size(22.dp)) { pencilGlyph(colors.content) } }
        }
    }
}

@Composable
private fun Divider(colors: BarColors) {
    Spacer(Modifier.width(1.dp).height(24.dp).background(colors.outline))
}

@Composable
private fun ActionButton(description: String, action: () -> Unit, glyph: @Composable () -> Unit) {
    Box(
        Modifier
            .width(44.dp)
            .fillMaxHeight()
            .semantics {
                role = Role.Button
                contentDescription = description
                onClick {
                    guard("key bar: $description") { action() }
                    true
                }
            }
            .pointerInput(action) {
                awaitEachGesture {
                    awaitFirstDown()
                    if (waitForUpOrCancellation() != null) guard("key bar: $description") { action() }
                }
            },
        contentAlignment = Alignment.Center
    ) { glyph() }
}
