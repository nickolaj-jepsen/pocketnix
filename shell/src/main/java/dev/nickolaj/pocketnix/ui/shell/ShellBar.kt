package dev.nickolaj.pocketnix.ui.shell

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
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
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.BarKeys
import dev.nickolaj.pocketnix.coreui.BarLayout
import dev.nickolaj.pocketnix.coreui.BarTouch
import dev.nickolaj.pocketnix.coreui.EXIT_FULL_SCREEN
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.PageKeys
import dev.nickolaj.pocketnix.coreui.PagedMenu
import dev.nickolaj.pocketnix.coreui.barLayout
import dev.nickolaj.pocketnix.coreui.chevronGlyph
import dev.nickolaj.pocketnix.coreui.exitFullscreenGlyph
import dev.nickolaj.pocketnix.coreui.extraKeyRows
import dev.nickolaj.pocketnix.coreui.hiddenModifier
import dev.nickolaj.pocketnix.coreui.hideKeyboardGlyph
import dev.nickolaj.pocketnix.coreui.keyboardOutlineGlyph
import dev.nickolaj.pocketnix.coreui.menuGlyph
import dev.nickolaj.pocketnix.coreui.overviewGlyph
import dev.nickolaj.pocketnix.coreui.swapGlyph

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

    /** Goes to the page that was used before, out of the overview too. */
    fun lastUsed()

    /** Opens the overview. In it, does what [lastUsed] does, or without such a window closes it. */
    fun overview()

    fun keyboard()

    fun hideKeyboard()

    /** Opens the list of all pages. With it open, does what [lastUsed] does, or without such a window closes it. */
    fun list()

    fun leaveFullscreen()

    /** Opens the menu, or closes it. */
    fun menu(open: Boolean)
}

/**
 * The shell's bar: the title and the ticks of [state], and its buttons. A tap on the title lists the pages, and one more goes
 * to the last used. A drag along any of it moves the strip and one up takes it to the overview; one down puts that or the keyboard away. [lit] marks the
 * overview's button, and [hides] the keyboard's: letting go does what it does. [menu] is read each time the menu opens, which [menuOpen] says it is;
 * [keyboard] is false where there's nothing to type into, and [exit] true over a page with the whole screen.
 *
 * While the person types, [keys] has the page's, which stand in the buttons' place and take touches while [ready]. The
 * title then says what letting go does.
 */
@Composable
fun ShellBar(
    state: BarState,
    actions: BarActions,
    menu: () -> List<MenuAction>,
    modifier: Modifier = Modifier,
    menuOpen: Boolean = false,
    lit: Boolean = state.overview,
    keyboard: Boolean = true,
    hides: Boolean = false,
    exit: Boolean = false,
    keys: PageKeys? = null,
    ready: () -> Boolean = { true }
) {
    val act by rememberUpdatedState(actions)
    val takes by rememberUpdatedState(ready)
    val places = remember { BarPlaces() }
    val touch = remember { BarTouch { takes() } }
    var titlePressed by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    // Its ticks stand for the strip's pages, which go from left to right in any language.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(
            modifier
                .fillMaxWidth()
                .height(BAR_HEIGHT_DP.dp)
                .background(colors.surfaceContainer)
                .onPlaced { places.bar = it }
                .pointerInput(Unit) { barGestures(places, touch, { titlePressed = it }) { act } }
        ) {
            if (keys != null) {
                val cue = when {
                    lit -> Cue.OVERVIEW
                    hides -> Cue.HIDE_KEYS
                    else -> null
                }
                TypingBar(state, act, menu, menuOpen, keys, touch, cue, titleless = exit, titlePressed = titlePressed) { places.title = it }
                return@Box
            }
            Row(Modifier.fillMaxSize().padding(start = 18.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Title(state, act, Modifier.weight(1f).onPlaced { places.title = it }, pressed = titlePressed)
                if (exit) BarButton(EXIT_FULL_SCREEN, { act.leaveFullscreen() }) { exitFullscreenGlyph(it) }
                if (keyboard) BarButton("Keyboard", { act.keyboard() }, lit = hides) { keyboardOutlineGlyph(it) }
                BarButton(overviewLabel(state), { act.overview() }, lit = lit) { if (state.overview && state.lastUsed) swapGlyph(it) else overviewGlyph(it) }
                MenuButton(act, menu, menuOpen)
            }
        }
    }
}

/** What letting go of the bar does, where it has no button to light. */
private enum class Cue(val label: String) {
    OVERVIEW("Overview"),
    HIDE_KEYS("Hide keys");

    fun DrawScope.glyph(color: Color) = if (this@Cue == OVERVIEW) overviewGlyph(color) else hideKeyboardGlyph(color)
}

@Composable
private fun TypingBar(
    state: BarState,
    act: BarActions,
    menu: () -> List<MenuAction>,
    menuOpen: Boolean,
    keys: PageKeys,
    touch: BarTouch,
    cue: Cue?,
    titleless: Boolean,
    titlePressed: Boolean,
    titleAt: (LayoutCoordinates) -> Unit
) {
    val config by keys.config.collectAsState()
    var turned by remember { mutableIntStateOf(0) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val layout = remember(maxWidth, config) { barLayout(maxWidth.value, extraKeyRows(config)) }
        val face = turned % layout.faces.size
        val start = if (layout.titled) BarLayout.START_DP else BarLayout.END_DP
        Row(Modifier.fillMaxSize().padding(start = start.dp, end = BarLayout.END_DP.dp), verticalAlignment = Alignment.CenterVertically) {
            when {
                titleless -> Box(Modifier.weight(1f)) {
                    // As far from the edge as the menu's glyph is from the other.
                    val back = (BarLayout.START_DP - BarLayout.END_DP).takeIf { layout.titled } ?: 0f
                    val shown = cue ?: Cue.HIDE_KEYS
                    val place = Modifier.offset(x = -back.dp).semantics { customActions = barAccessibility(state, act, list = true) }
                    BarButton(HIDE_KEYBOARD, { act.hideKeyboard() }, place, lit = cue != null) { with(shown) { glyph(it) } }
                }

                layout.titled -> Title(state, act, Modifier.weight(1f).onPlaced(titleAt), cue, pressed = titlePressed)

                else -> Place(state, act, Modifier.weight(1f).onPlaced(titleAt), cue, pressed = titlePressed)
            }
            Spacer(Modifier.width(BarLayout.BEFORE_KEYS_DP.dp))
            BarKeys(layout, face, keys, touch)
            Spacer(Modifier.width(BarLayout.AFTER_KEYS_DP.dp))
            if (layout.faces.size > 1) MoreKeys(face, layout.faces.size, hiddenModifier(layout, face, keys)) { turned = face + 1 }
            MenuButton(act, menu, menuOpen, Modifier.width(BarLayout.BUTTON_DP.dp))
        }
    }
}

/** Turns the keys to the next face, and from the last to the first. [on] names a modifier that's on and has its key on another. */
@Composable
private fun MoreKeys(face: Int, faces: Int, on: String?, turn: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val last = face == faces - 1
    val container by animateColorAsState(if (on != null) colors.secondaryContainer else Color.Transparent, tween(BAR_ANIM_MS), label = "moreKeysBg")
    val content by animateColorAsState(if (on != null) colors.onSecondaryContainer else colors.onSurfaceVariant, tween(BAR_ANIM_MS), label = "moreKeysInk")
    Column(
        Modifier
            .size(BarLayout.BUTTON_DP.dp, 48.dp)
            .clip(CUE_SHAPE)
            .background(container)
            .clickable(role = Role.Button, onClickLabel = if (last) "First keys" else "Next keys", onClick = turn)
            .semantics(mergeDescendants = true) {
                contentDescription = "More keys"
                stateDescription = listOfNotNull("${face + 1} of $faces", on?.let { "$it is on" }).joinToString()
            },
        Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
        Alignment.CenterHorizontally
    ) {
        Canvas(Modifier.size(22.dp)) { chevronGlyph(content, if (last) 270f else 90f) }
        if (on != null) {
            Text(on, color = content, fontSize = 11.sp, lineHeight = 12.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.clearAndSetSemantics {})
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                repeat(faces) { Box(Modifier.size(4.dp).background(content.copy(alpha = if (it == face) 0.9f else 0.3f), CircleShape)) }
            }
        }
    }
}

@Composable
private fun MenuButton(act: BarActions, menu: () -> List<MenuAction>, open: Boolean, modifier: Modifier = Modifier) {
    Box {
        BarButton("Menu", { act.menu(true) }, modifier) { menuGlyph(it) }
        PagedMenu(open, onDismiss = { act.menu(false) }) { guard("building the menu", emptyList()) { menu() } }
    }
}

/** What a tap on lists the pages, lit with [cue] while there is one. */
@Composable
private fun PagesButton(
    state: BarState,
    act: BarActions,
    modifier: Modifier,
    cue: Cue?,
    pressed: Boolean,
    alignment: Alignment.Horizontal,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val target = when {
        cue != null -> colors.secondaryContainer
        pressed -> colors.onSurface.copy(alpha = 0.08f)
        else -> Color.Transparent
    }
    val lit by animateColorAsState(target, tween(BAR_ANIM_MS), label = "pagesBtnBg")
    Column(
        modifier.fillMaxHeight().padding(vertical = 4.dp).drawBehind {
            val out = CUE_OUT.toPx()
            drawRoundRect(lit, Offset(-out, 0f), Size(size.width + out, size.height), CornerRadius(CUE_CORNER.toPx()))
        }.semantics(mergeDescendants = true) {
            role = Role.Button
            onClick(listLabel(state)) { guard("bar: pages", false) { act.list().let { true } } }
            customActions = barAccessibility(state, act)
        },
        Arrangement.spacedBy(5.dp, Alignment.CenterVertically),
        alignment,
        content
    )
}

@Composable
private fun Title(state: BarState, act: BarActions, modifier: Modifier, cue: Cue? = null, pressed: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    PagesButton(state, act, modifier, cue, pressed, Alignment.Start) {
        val content by animateColorAsState(if (cue != null) colors.onSecondaryContainer else colors.onSurface, tween(BAR_ANIM_MS), label = "titleInk")
        val swap = state.swap.takeIf { cue == null }
        val host = state.host.takeIf { cue == null && swap == null }
        Row(horizontalArrangement = Arrangement.spacedBy(if (host != null) 5.dp else 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (swap != null) Canvas(Modifier.size(18.dp)) { swapGlyph(content) }
            if (host != null) StatusDot(state.light, sizeDp = 6)
            AfterHost(host) {
                Text(cue?.label ?: swap ?: state.title, color = content, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        TickRow(state, Modifier.fillMaxWidth())
    }
}

/** The page's [title] behind the name of its [host], if there is one and [hostRoom] leaves it any. */
@Composable
private fun AfterHost(host: String?, title: @Composable () -> Unit) {
    if (host == null) return title()
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Layout({
        Text(host, color = color, fontSize = 13.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("·", color = color, fontSize = 14.sp, lineHeight = 20.sp)
        title()
    }) { (name, point, page), c ->
        val gap = 5.dp.roundToPx()
        val between = point.measure(Constraints())
        val room = (c.maxWidth - between.width - 2 * gap).coerceAtLeast(0)
        val width = hostRoom(room, name.maxIntrinsicWidth(c.maxHeight), page.maxIntrinsicWidth(c.maxHeight), HOST_LEAST.roundToPx())
        val row = if (width == 0) {
            listOf(page.measure(Constraints(maxWidth = c.maxWidth)))
        } else {
            listOf(name.measure(Constraints(maxWidth = width)), between, page.measure(Constraints(maxWidth = room - width)))
        }
        val height = row.maxOf { it.height }
        layout(row.sumOf { it.width } + (row.size - 1) * gap, height) {
            var x = 0
            for (p in row) {
                p.place(x, (height - p.height) / 2)
                x += p.width + gap
            }
        }
    }
}

/** Where the page is in the strip, on a bar without room for its title. */
@Composable
private fun Place(state: BarState, act: BarActions, modifier: Modifier, cue: Cue?, pressed: Boolean) {
    val colors = MaterialTheme.colorScheme
    PagesButton(state, act, modifier, cue, pressed, Alignment.CenterHorizontally) {
        if (cue != null) {
            Canvas(Modifier.size(24.dp)) { with(cue) { glyph(colors.onSecondaryContainer) } }
        } else if (state.swap != null) {
            Canvas(Modifier.size(24.dp).semantics { contentDescription = state.swap }) { swapGlyph(colors.onSurface) }
        } else {
            val spoken = Modifier.semantics { contentDescription = state.title }
            val number = "${state.at + 1}/${state.pages}"
            // However large the text: a number that's cut off is another one.
            val size = with(LocalDensity.current) { minOf(13.sp.toDp(), (BarLayout.PLACE_DP / (DIGIT_ADVANCE * number.length)).dp).toSp() }
            Text(number, spoken, colors.onSurface, fontSize = size, lineHeight = 16.sp, letterSpacing = 0.sp, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false)
            TickRow(state, Modifier.width(PLACE_TICKS_WIDTH), PLACE_TICKS)
        }
    }
}

private val CUE_CORNER = 16.dp
private val CUE_SHAPE = RoundedCornerShape(CUE_CORNER)

/** How far a lit title's ground goes out to its left, where the bar has nothing. */
private val CUE_OUT = 10.dp

/** Less of a host's name than this says nothing. */
private val HOST_LEAST = 48.dp

/** How wide a digit is at most, of its size. */
private const val DIGIT_ADVANCE = 0.6f

/** The ticks of a [Place] are this much smaller. */
private const val PLACE_TICKS = 0.55f
private val PLACE_TICKS_WIDTH = 40.dp

/** What the overview's button does now. */
internal fun overviewLabel(state: BarState): String = when {
    !state.overview -> "Overview"
    state.lastUsed -> LAST_USED
    else -> "Close overview"
}

/** What a tap on the title does now. */
internal fun listLabel(state: BarState): String = if (state.swap != null) LAST_USED else LIST_PAGES

private const val LAST_USED = "Last used page"
private const val LIST_PAGES = "List all pages"

/** The bar's button over a page with the whole screen, and the menu's entry. */
internal const val HIDE_KEYBOARD = "Hide keyboard"

/** [list] for a part that doesn't do that when it's tapped. */
private fun barAccessibility(state: BarState, actions: BarActions, list: Boolean = false): List<CustomAccessibilityAction> {
    fun action(label: String, run: () -> Unit) = CustomAccessibilityAction(label) { guard("bar: $label", false) { run().let { true } } }
    return listOfNotNull(
        if (list) action(listLabel(state)) { actions.list() } else null,
        action("Next") { actions.step(1) },
        action("Previous") { actions.step(-1) },
        action(overviewLabel(state)) { actions.overview() },
        if (!state.overview && state.lastUsed) action(LAST_USED) { actions.lastUsed() } else null
    ) + state.wants.map { (page, title) -> action("Go to $title, which wants attention") { actions.go(page) } }
}

/** As many ticks as [modifier] leaves room for, [scale] of their size. */
@Composable
private fun TickRow(state: BarState, modifier: Modifier = Modifier, scale: Float = 1f) {
    val colors = MaterialTheme.colorScheme
    Canvas(modifier.height((TICK_DOT * scale).dp).clearAndSetSemantics { contentDescription = "Page ${state.at + 1} of ${state.pages}" }) {
        val unit = scale.dp.toPx()
        val spots = state.spots(size.width / unit)
        for (s in spots) {
            val left = s.left * unit
            val wide = s.width * unit
            if (!s.end) {
                val high = 4 * unit
                drawRoundRect(if (s.page == state.at) colors.primary else colors.outline, Offset(left, (size.height - high) / 2), Size(wide, high), CornerRadius(high / 2))
            }
            if (s.end || s.page in state.wants) drawCircle(colors.primary, TICK_DOT * unit / 2, Offset(left + wide / 2, size.height / 2))
        }
    }
}

@Composable
private fun BarButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, lit: Boolean = false, glyph: DrawScope.(Color) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val container by animateColorAsState(if (lit) colors.secondaryContainer else Color.Transparent, tween(BAR_ANIM_MS), label = "barBtnBg")
    val content by animateColorAsState(if (lit) colors.onSecondaryContainer else colors.onSurfaceVariant, tween(BAR_ANIM_MS), label = "barBtnInk")
    IconButton(
        onClick = { guard("bar: $label", onClick) },
        modifier = modifier.size(48.dp).semantics { contentDescription = label },
        colors = IconButtonDefaults.iconButtonColors(containerColor = container, contentColor = content)
    ) {
        Canvas(Modifier.size(24.dp)) { glyph(content) }
    }
}

private const val BAR_ANIM_MS = 120

/** Where the bar's parts are, for telling what a tap is on. */
private class BarPlaces {
    var bar: LayoutCoordinates? = null
    var title: LayoutCoordinates? = null

    private fun bounds(part: LayoutCoordinates?): Rect? {
        val b = bar?.takeIf { it.isAttached } ?: return null
        return part?.takeIf { it.isAttached }?.let(b::localBoundingBoxOf)
    }

    /** Where [at] is in the window, in which the bar itself moves with the keyboard. */
    fun inWindow(at: Offset): Offset = bar?.takeIf { it.isAttached }?.localToWindow(at) ?: at

    fun onButton(at: Offset): Boolean = bounds(title)?.let { at.x > it.right } ?: true
}

private suspend fun PointerInputScope.barGestures(places: BarPlaces, touch: BarTouch, onTitlePressed: (Boolean) -> Unit, actions: () -> BarActions) {
    val gesture = BarGesture(density)
    awaitEachGesture {
        // Before the buttons get it: a swipe that begins on one is the bar's.
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        touch.begins()
        val onTitle = !places.onButton(down.position)
        if (onTitle) onTitlePressed(true)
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

                BarAction.Tap -> if (!places.onButton(at)) actions().list()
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
                if (touch.taken) {
                    act(gesture.taken(), at)
                    break
                }
                if (event.changes.count { it.pressed } > 1) {
                    act(gesture.secondFinger(), at)
                    break
                }
                val on = places.inWindow(at)
                velocity.addPosition(change.uptimeMillis, on)
                val action = if (change.pressed) {
                    gesture.move(on.x, on.y, touch.onKey)
                } else {
                    velocity.calculateVelocity().let { gesture.up(on.x, on.y, it.x, it.y) }
                }
                if (action != BarAction.None && action != BarAction.Tap) {
                    taken = true
                    onTitlePressed(false)
                }
                if (taken) change.consume()
                act(action, at)
                if (!change.pressed) break
            }
        } finally {
            onTitlePressed(false)
            // The bar went from under the finger.
            if (dragging) guard("bar: gone") { actions().cancel() }
        }
    }
}

const val BAR_HEIGHT_DP = 56
