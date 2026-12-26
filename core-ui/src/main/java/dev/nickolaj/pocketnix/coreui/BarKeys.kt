package dev.nickolaj.pocketnix.coreui

import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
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
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import dev.nickolaj.pocketnix.agent.ExtraKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val GROUP_HEIGHT = 44.dp
private val KEY_SHAPE = RoundedCornerShape(12.dp)

/** Between the bar and the arrows' pad: the lines over the bar are the ones being typed. */
private val ARROWS_LIFT = 40.dp

/** How far the finger goes from where it came down on the arrows key to point at one. */
private val ARROW_AWAY = 14.dp

/** One [face] of [layout]'s keys, as high as the bar they are on. They type into [keys]' page; [touch] is the bar's. */
@Composable
fun BarKeys(layout: BarLayout, face: Int, keys: PageKeys, touch: BarTouch, modifier: Modifier = Modifier) {
    val label = labelSize(layout.faces[face].filterNot(::hasGlyph).map(::labelOf), layout.key)
    Box(modifier.width(layout.keys.dp).fillMaxHeight(), Alignment.Center) {
        Box(Modifier.fillMaxWidth().height(GROUP_HEIGHT).background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape))
        val shown = layout.faces[face]
        val states by keys.modifiers.states.collectAsState()
        // Under a finger still, on a face that was turned away: without its key the touch would end, and let go of it.
        val held = layout.faces.flatten().filter { it !in shown && states[modifierOf(it)] == Modifiers.State.HELD }
        Row(Modifier.fillMaxSize()) {
            for (k in shown + held) {
                key(k, keys) {
                    val there = k in shown
                    val cell = Modifier.width(if (there) layout.key.dp else 0.dp).fillMaxHeight().graphicsLayer { alpha = if (there) 1f else 0f }
                    if (ExtraKeys.isArrows(k.key)) ArrowsStick(keys, touch, cell) else BarKey(k, keys, touch, label, cell)
                }
            }
        }
    }
}

private fun modifierOf(key: ExtraKey) = (ExtraKeys.action(key.key) as? KeyAction.Toggle)?.modifier

/** The name of a modifier that's on and has no key on [face], the first if there are more, for the button that turns to it. */
@Composable
fun hiddenModifier(layout: BarLayout, face: Int, keys: PageKeys): String? {
    val states by keys.modifiers.states.collectAsState()
    val shown = layout.faces[face].mapNotNull(::modifierOf)
    return states.entries.firstOrNull { (m, state) -> state != Modifiers.State.OFF && m !in shown }?.let { ExtraKeys.label(it.key.name) }
}

/** Runs [once] when the key has been held for a while, and with [repeats] over and over from then on. */
private fun CoroutineScope.held(repeats: Boolean, once: () -> Unit): Job = launch {
    delay(REPEAT_DELAY_MS)
    once()
    while (repeats) {
        delay(REPEAT_INTERVAL_MS)
        once()
    }
}

// A modifier that's on for one key goes with the first press, and the repeats would be of another key.
private fun PageKeys.mayRepeat() = Modifiers.State.ONCE !in modifiers.states.value.values

@Composable
private fun BarKey(key: ExtraKey, keys: PageKeys, touch: BarTouch, labelSize: TextUnit, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val rest = remember(key) { rest(key) }
    val states by keys.modifiers.states.collectAsState()
    val state = (rest as? Rest.Holds)?.let { states[it.modifier] }
    var pressed by remember { mutableStateOf(false) }

    // Its resting finger has sent something.
    var sent by remember { mutableStateOf(false) }
    val (targetFill, targetContent) = when {
        state == Modifiers.State.LOCKED -> colors.primary to colors.onPrimary
        sent || state == Modifiers.State.ONCE || state == Modifiers.State.HELD -> colors.secondaryContainer to colors.onSecondaryContainer
        pressed -> colors.onSurface.copy(alpha = 0.12f) to colors.onSurface
        else -> Color.Transparent to colors.onSurface
    }
    val fill by animateColorAsState(targetFill, tween(KEY_ANIM_MS), label = "barKeyFill")
    val content by animateColorAsState(targetContent, tween(KEY_ANIM_MS), label = "barKeyInk")

    fun atRest() = if (rest is Rest.Sends) keys.press(rest.key, rest.shifted) else keys.press(key.key)
    Box(
        modifier
            // The gestures are raw pointer input, which a screen reader can't trigger.
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = key.label ?: ExtraKeys.spoken(key.key)
                when (state) {
                    Modifiers.State.ONCE -> stateDescription = "On for the next key"
                    Modifiers.State.LOCKED -> stateDescription = "Locked on"
                    else -> {}
                }
                onClick {
                    keys.press(key.key)
                    true
                }
                if (rest is Rest.Sends) customActions = listOf(action((if (rest.shifted) "Shift " else "") + ExtraKeys.spoken(rest.key), ::atRest))
            }
            .pointerInput(key, keys) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    if (!touch.ready()) return@awaitEachGesture
                    val slop = viewConfiguration.touchSlop
                    val finger = KeyTouch(size.width.toFloat(), size.height.toFloat(), down.position.y, popup = false, swipe = 0f, slackX = slop, slackY = slop)
                    val holds = (rest as? Rest.Holds)?.modifier
                    var chord = false
                    sent = false
                    pressed = true
                    touch.began { if (holds != null) keys.modifiers.chorded(holds, Modifiers.Holder.TOUCH) else sent }
                    holds?.let { keys.modifiers.hold(it, Modifiers.Holder.TOUCH) }
                    val job = if (rest is Rest.Sends || rest == Rest.Repeats) {
                        scope.held(repeats = rest == Rest.Repeats && keys.mayRepeat()) {
                            sent = true
                            finger.repeated()
                            atRest()
                        }
                    } else {
                        null
                    }
                    // The gesture is cancelled when the key goes from under the finger.
                    try {
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            // The bar has taken it for a swipe.
                            if (change.isConsumed) finger.cancel() else finger.moved(change.position.x, change.position.y)
                            if (!finger.holds) {
                                job?.cancel()
                                pressed = false
                            }
                            if (change.isConsumed || !change.pressed) break
                        }
                    } finally {
                        job?.cancel()
                        pressed = false
                        sent = false
                        chord = holds != null && !keys.modifiers.letGo(holds, Modifiers.Holder.TOUCH)
                    }
                    if (!chord && finger.lifted() != null) keys.press(key.key)
                }
            }
            .padding(horizontal = 1.dp, vertical = 8.dp)
            .background(fill, KEY_SHAPE),
        contentAlignment = Alignment.Center
    ) {
        if (hasGlyph(key)) {
            Canvas(Modifier.size(24.dp)) { enterGlyph(colors.primary) }
        } else {
            Text(labelOf(key), color = content, fontSize = labelSize, fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false)
        }
        key.popup?.let {
            Text(
                ExtraKeys.label(it),
                color = content.copy(alpha = 0.6f),
                fontSize = labelSize * POPUP_LABEL,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.align(Alignment.TopEnd).padding(top = 1.dp, end = 6.dp)
            )
        }
    }
}

private val ENTER = ExtraKeys.action("ENTER")

/** It has a picture in its label's place. */
private fun hasGlyph(key: ExtraKey) = ExtraKeys.isArrows(key.key) || ExtraKeys.action(key.key) == ENTER

private fun action(label: String, run: () -> Unit) = CustomAccessibilityAction(label) {
    run()
    true
}

private fun labelOf(key: ExtraKey) = key.label ?: ExtraKeys.label(key.key)

/** The one size of a face's [labels], so that the longest fits a key [width] dp wide: like the phone keyboard's, they don't grow over their keys. */
@Composable
private fun labelSize(labels: List<String>, width: Float): TextUnit = with(LocalDensity.current) {
    minOf(LABEL.toDp(), ((width - LABEL_MARGIN_DP) / (MONOSPACE_ADVANCE * (labels.maxOfOrNull { it.length } ?: 0).coerceAtLeast(1))).dp).toSp()
}

private val LABEL = 14.sp
private const val LABEL_MARGIN_DP = 6

/** The size of a popup's label, of the key's own. */
private const val POPUP_LABEL = 0.65f

/** How wide a character of a monospace font is, of its size. */
private const val MONOSPACE_ADVANCE = 0.6f

/** Where a key is in the window, in which the bar it's on moves with the keyboard under a finger that doesn't. */
private class Place {
    var key: LayoutCoordinates? = null

    fun inWindow(at: Offset): Offset = key?.takeIf { it.isAttached }?.localToWindow(at) ?: at
}

/**
 * The arrows key: a finger that goes off it in some direction presses that arrow, and holds it. A pad over the bar shows
 * which. A tap leaves the pad open, to tap its arrows, until a touch elsewhere.
 */
@Composable
private fun ArrowsStick(keys: PageKeys, touch: BarTouch, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val theme = MaterialTheme.colorScheme
    val colors = remember(theme) { BarColors.from(theme, pill = theme.surfaceContainerHigh) }
    var pad by remember { mutableStateOf(Pad.CLOSED) }
    var hot by remember { mutableStateOf<String?>(null) }
    var dismissedAt by remember { mutableLongStateOf(0L) }
    val place = remember { Place() }
    Box(
        modifier
            .semantics {
                role = Role.Button
                contentDescription = "Arrows"
                onClick {
                    pad = Pad.OPEN
                    true
                }
                customActions = listOf("UP", "DOWN", "LEFT", "RIGHT").map { action(ExtraKeys.spoken(it)) { keys.press(it) } }
            }
            .onPlaced { place.key = it }
            .pointerInput(keys) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    if (!touch.ready()) return@awaitEachGesture
                    touch.began { true }
                    val from = place.inWindow(down.position)
                    if (pad == Pad.OPEN || SystemClock.uptimeMillis() - dismissedAt < PAD_REOPEN_GUARD_MS) {
                        pad = Pad.CLOSED
                        waitForUpOrCancellation()
                        return@awaitEachGesture
                    }
                    pad = Pad.HELD
                    var used = false
                    var job: Job? = null
                    try {
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            // Taken away, it's no tap.
                            if (change.isConsumed) used = true
                            if (change.isConsumed || !change.pressed) break
                            val away = place.inWindow(change.position) - from
                            val towards = arrowTowards(away.x, away.y, ARROW_AWAY.toPx(), hot)
                            if (towards == hot) continue
                            job?.cancel()
                            hot = towards
                            if (towards != null) {
                                used = true
                                job = if (keys.mayRepeat()) scope.held(repeats = true) { keys.press(towards) } else null
                                keys.press(towards)
                            }
                        }
                    } finally {
                        job?.cancel()
                        hot = null
                        pad = Pad.CLOSED
                    }
                    if (!used) pad = Pad.OPEN
                }
            }
            .padding(horizontal = 1.dp, vertical = 8.dp)
            .background(if (pad == Pad.CLOSED) Color.Transparent else theme.secondaryContainer, KEY_SHAPE),
        contentAlignment = Alignment.Center
    ) {
        val content = if (pad == Pad.CLOSED) theme.onSurface else theme.onSecondaryContainer
        Canvas(Modifier.size(20.dp)) { arrowsGlyph(content) }
        if (pad != Pad.CLOSED) {
            val lift = with(LocalDensity.current) { ARROWS_LIFT.roundToPx() }
            Popup(
                popupPositionProvider = remember(lift) { PadPosition(lift) },
                onDismissRequest = {
                    if (pad == Pad.OPEN) {
                        pad = Pad.CLOSED
                        dismissedAt = SystemClock.uptimeMillis()
                    }
                },
                // Not focusable: the phone keyboard keeps the page's focus.
                properties = PopupProperties(focusable = false)
            ) {
                ArrowPad(hot, keys::press, colors)
            }
        }
    }
}
