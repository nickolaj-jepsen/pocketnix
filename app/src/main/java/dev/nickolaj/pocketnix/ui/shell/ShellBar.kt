package dev.nickolaj.pocketnix.ui.shell

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.PagedMenu
import dev.nickolaj.pocketnix.coreui.exitFullscreenGlyph
import dev.nickolaj.pocketnix.coreui.keyboardOutlineGlyph
import dev.nickolaj.pocketnix.coreui.menuGlyph
import dev.nickolaj.pocketnix.coreui.overviewGlyph
import dev.nickolaj.pocketnix.coreui.swapGlyph
import dev.nickolaj.pocketnix.gui.EXIT_FULL_SCREEN

/** What the bar asks for. The first four are [StripView]'s of the same names. */
interface BarActions {
    fun grab()

    /** Let go of slowly now, it's a swipe [down]. */
    fun drag(dx: Float, up: Float, down: Boolean)

    /** [down] puts away what is open: [BackOrder.swipeDown]. */
    fun release(vx: Float, up: Float, down: Boolean)
    fun cancel()

    /** Goes to page [page] of [Strip.stops]. */
    fun go(page: Int)

    /** Goes [by] pages to the right, or left when negative. */
    fun step(by: Int)

    /** Goes to [Strip.lastUsed], out of the overview too. */
    fun lastUsed()

    /** Opens the overview. In it, does what [lastUsed] does, or without such a window closes it. */
    fun overview()

    fun keyboard()

    fun leaveFullscreen()

    /** The menu is about to open. */
    fun menuOpens()
}

/**
 * The shell's bar: the title and the ticks of [state], and its buttons. A drag along any of it moves the strip and one up
 * takes it to the overview; one down puts that or the keyboard away. [lit] marks the overview's button, and [hides] the
 * keyboard's: letting go does what it does. [menu] is read each
 * time the menu opens; [keyboard] is false where there's nothing to type into, and [exit] true over a page with the whole screen.
 */
@Composable
fun ShellBar(state: BarState, actions: BarActions, menu: () -> List<MenuAction>, modifier: Modifier = Modifier, lit: Boolean = state.overview, keyboard: Boolean = true, hides: Boolean = false, exit: Boolean = false) {
    val shown by rememberUpdatedState(state)
    val act by rememberUpdatedState(actions)
    val places = remember { BarPlaces() }
    val colors = MaterialTheme.colorScheme
    // Its ticks stand for the strip's pages, which go from left to right in any language.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Row(
            modifier
                .fillMaxWidth()
                .height(BAR_HEIGHT_DP.dp)
                .background(colors.surfaceContainer)
                .onPlaced { places.bar = it }
                .pointerInput(Unit) { barGestures(places, { shown }, { act }) }
                .padding(start = 18.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                Modifier.weight(1f).fillMaxHeight().onPlaced { places.title = it }.semantics(mergeDescendants = true) { customActions = barAccessibility(state, actions) },
                verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically)
            ) {
                Text(state.title, color = colors.onSurface, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                TickRow(state, places)
            }
            if (exit) BarButton(EXIT_FULL_SCREEN, { act.leaveFullscreen() }) { exitFullscreenGlyph(it) }
            if (keyboard) BarButton("Keyboard", { act.keyboard() }, lit = hides) { keyboardOutlineGlyph(it) }
            BarButton(overviewLabel(state), { act.overview() }, lit = lit) { if (state.overview && state.lastUsed) swapGlyph(it) else overviewGlyph(it) }
            Box {
                var open by remember { mutableStateOf(false) }
                BarButton("Window menu", {
                    act.menuOpens()
                    open = true
                }) { menuGlyph(it) }
                PagedMenu(open, onDismiss = { open = false }) { guard("building the window menu", emptyList()) { menu() } }
            }
        }
    }
}

/** What the overview's button does now. */
internal fun overviewLabel(state: BarState): String = when {
    !state.overview -> "Overview"
    state.lastUsed -> LAST_USED
    else -> "Close overview"
}

private const val LAST_USED = "Last used window"

private fun barAccessibility(state: BarState, actions: BarActions): List<CustomAccessibilityAction> {
    fun action(label: String, run: () -> Unit) = CustomAccessibilityAction(label) { guard("bar: $label", false) { run().let { true } } }
    return listOfNotNull(
        action("Next") { actions.step(1) },
        action("Previous") { actions.step(-1) },
        action(overviewLabel(state)) { actions.overview() },
        if (!state.overview && state.lastUsed) action(LAST_USED) { actions.lastUsed() } else null
    ) + state.wants.map { (page, title) -> action("Go to $title, which wants attention") { actions.go(page) } }
}

@Composable
private fun TickRow(state: BarState, places: BarPlaces) {
    val colors = MaterialTheme.colorScheme
    val spots = remember(state) { barSpots(state) }
    val width = spots.lastOrNull()?.let { it.left + it.width } ?: 0f
    val what = if (state.overview || state.at == state.pages - 1) "Page" else "Column"
    Canvas(
        Modifier
            .width(width.dp)
            .height(TICK_DOT.dp)
            .clipToBounds()
            .onPlaced { places.ticks = it }
            .clearAndSetSemantics { contentDescription = "$what ${state.at + 1} of ${state.pages}" }
    ) {
        val dot = TICK_DOT.dp.toPx() / 2
        for (s in spots) {
            val left = s.left.dp.toPx()
            val wide = s.width.dp.toPx()
            if (!s.end) {
                val high = 4.dp.toPx()
                drawRoundRect(if (s.page == state.at) colors.primary else colors.outline, Offset(left, (size.height - high) / 2), Size(wide, high), CornerRadius(high / 2))
            }
            if (s.end || s.page in state.wants) drawCircle(colors.primary, dot, Offset(left + wide / 2, size.height / 2))
        }
    }
}

private fun barSpots(state: BarState) = ticks(state.pages, state.at, state.wants.keys).spots(state.at)

@Composable
private fun BarButton(label: String, onClick: () -> Unit, lit: Boolean = false, glyph: DrawScope.(Color) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val content = if (lit) colors.onSecondaryContainer else colors.onSurfaceVariant
    IconButton(
        onClick = { guard("bar: $label", onClick) },
        modifier = Modifier.size(48.dp).semantics { contentDescription = label },
        colors = IconButtonDefaults.iconButtonColors(containerColor = if (lit) colors.secondaryContainer else Color.Transparent, contentColor = content)
    ) {
        Canvas(Modifier.size(24.dp)) { glyph(content) }
    }
}

/** Where the bar's parts are, for telling what a tap is on. */
private class BarPlaces {
    var bar: LayoutCoordinates? = null
    var title: LayoutCoordinates? = null
    var ticks: LayoutCoordinates? = null

    private fun bounds(part: LayoutCoordinates?): Rect? {
        val b = bar?.takeIf { it.isAttached } ?: return null
        return part?.takeIf { it.isAttached }?.let(b::localBoundingBoxOf)
    }

    /** Where [at] is in the window, in which the bar itself moves with the keyboard. */
    fun inWindow(at: Offset): Offset = bar?.takeIf { it.isAttached }?.localToWindow(at) ?: at

    fun onButton(at: Offset): Boolean = bounds(title)?.let { at.x > it.right } ?: true

    /** How far right of the first tick [at] is, in pixels; null well above the ticks. */
    fun alongTicks(at: Offset): Float? = bounds(ticks)?.takeIf { at.y >= it.top - it.height / 2 }?.let { at.x - it.left }
}

private suspend fun PointerInputScope.barGestures(places: BarPlaces, state: () -> BarState, actions: () -> BarActions) {
    val gesture = BarGesture(density)
    awaitEachGesture {
        // Before the buttons get it: a swipe that begins on one is the bar's.
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val from = places.inWindow(down.position)
        val velocity = VelocityTracker().apply { addPosition(down.uptimeMillis, from) }
        gesture.down(from.x, from.y)
        var dragging = false
        var taken = false
        fun act(action: BarAction, at: Offset) = guard("bar: $action") {
            when (action) {
                BarAction.None -> {}

                BarAction.Grab -> {
                    dragging = true
                    actions().grab()
                }

                is BarAction.Drag -> actions().drag(action.dx, action.up, action.down)

                is BarAction.Release -> {
                    dragging = false
                    actions().release(action.vx, action.up, action.down)
                }

                BarAction.Settle -> {
                    dragging = false
                    actions().release(0f, 0f, down = false)
                }

                BarAction.Cancel -> {
                    dragging = false
                    actions().cancel()
                }

                BarAction.Tap, BarAction.DoubleTap -> {
                    val page = places.alongTicks(at)?.let { barSpots(state()).pageAt(it / density) }
                    // The first of two taps counts only for the title.
                    if (page != null || places.onButton(at)) gesture.cancel()
                    if (places.onButton(at)) return@guard
                    if (page != null) {
                        actions().go(page)
                    } else if (action == BarAction.DoubleTap) {
                        actions().lastUsed()
                    }
                }
            }
        }
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                val at = change.position
                if (change.isConsumed) {
                    // Nobody is before this in the pass: that's how Compose says the touch was taken away.
                    act(gesture.cancel(), at)
                    break
                }
                if (event.changes.count { it.pressed } > 1) {
                    act(gesture.secondFinger(), at)
                    break
                }
                val on = places.inWindow(at)
                velocity.addPosition(change.uptimeMillis, on)
                val action = if (change.pressed) {
                    gesture.move(on.x, on.y)
                } else {
                    velocity.calculateVelocity().let { gesture.up(on.x, on.y, change.uptimeMillis, it.x, it.y) }
                }
                if (action != BarAction.None && action != BarAction.Tap && action != BarAction.DoubleTap) taken = true
                if (taken) change.consume()
                act(action, at)
                if (!change.pressed) break
            }
        } finally {
            // The bar went from under the finger.
            if (dragging) guard("bar: gone") { actions().cancel() }
        }
    }
}

const val BAR_HEIGHT_DP = 56
