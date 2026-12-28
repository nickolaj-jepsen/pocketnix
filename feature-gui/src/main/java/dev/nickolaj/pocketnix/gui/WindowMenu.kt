package dev.nickolaj.pocketnix.gui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.EXIT_FULL_SCREEN
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.PagedMenu
import dev.nickolaj.pocketnix.coreui.exitFullscreenGlyph
import dev.nickolaj.pocketnix.coreui.keyboardOutlineGlyph
import dev.nickolaj.pocketnix.coreui.menuGlyph

const val MOVE_BACK = "Move back to pocketnix"
const val POP_OUT = "Pop out"
const val SHOW_ON_MONITOR = "Show on monitor"
const val SHOW_ON_PHONE = "Show on phone"
const val FULL_SCREEN = "Full screen"
const val SHOW_ANDROID_BARS = "Show Android's bars"
const val HIDE_ANDROID_BARS = "Hide Android's bars"

/**
 * Window [id]'s menu (docs/gui.md, Window controls), read when it opens: on a page of the strip, and popped out, where
 * [moveBack] returns it. [newWindow] opens another of its app, null where there's none to start. Settings apply to every
 * open window of the app at once. While the window is on a monitor they and the zoom, which are the phone's, aren't in it.
 */
internal fun windowMenu(gui: GuiBackend, id: Int, newWindow: (() -> Unit)?, moveBack: (() -> Unit)? = null, close: () -> Unit = { gui.requestClose(id) }): List<MenuAction> = buildList {
    val full = gui.fullscreen(id)
    if (newWindow != null) add(MenuAction("New window", run = newWindow))
    add(MenuAction(if (full) EXIT_FULL_SCREEN else FULL_SCREEN) { gui.setFullscreen(id, !full) })
    if (gui.onMonitor(id)) {
        // A full-screen window hides Android's bars anyway.
        if (!full) add(monitorBars(gui))
        add(MenuAction(SHOW_ON_PHONE) { gui.showOnPhone(id) })
    } else {
        addAll(phoneSettings(gui, id))
        if (moveBack != null) {
            add(MenuAction(MOVE_BACK, run = moveBack))
        } else if (gui.canMoveOut) {
            add(MenuAction(POP_OUT) { gui.popOut(id) })
        }
        if (gui.canShowOnMonitor) add(MenuAction(SHOW_ON_MONITOR) { gui.showOnMonitor(id) })
    }
    add(MenuAction("Close", run = close))
}

/** The switch for Android's bars on the monitor. */
private fun monitorBars(gui: GuiBackend): MenuAction {
    val shown = gui.monitorBars
    return MenuAction(if (shown) HIDE_ANDROID_BARS else SHOW_ANDROID_BARS) { gui.monitorBars = !shown }
}

private fun phoneSettings(gui: GuiBackend, id: Int): List<MenuAction> {
    val app = gui.appKey(id)
    val choice = gui.appSettings.of(app)
    val input = gui.inputInEffect(id)
    val surface = gui.surfaceOf(id)
    return buildList {
        // Pinch and pan are pocketnix's in the other modes; in Touch mode they're the app's unless this is on.
        if (surface != null && input == InputMode.TOUCH) {
            add(MenuAction("Zoom", checked = surface.zooming) { surface.zooming = !surface.zooming })
        }
        if (surface != null && surface.zoom.zoomed) {
            add(
                MenuAction("Reset zoom") {
                    surface.zooming = false
                    surface.resetZoom()
                }
            )
        }
        add(
            MenuAction(
                "Size: ${choice.size.label}",
                children = SizePreset.entries.map { p ->
                    MenuAction(p.label, checked = p == choice.size) { gui.appSettings.setSize(app, p) }
                }
            )
        )
        add(
            MenuAction(
                "Input: ${input.label}",
                children = InputMode.entries.map { m ->
                    val missing = m == InputMode.TOUCH && !gui.hasTouch(id)
                    MenuAction(if (missing) "${m.label} (this app has no touch)" else m.label, enabled = !missing, checked = m == input) { gui.appSettings.setInput(app, m) }
                }
            )
        )
        if (choice.overridden) add(MenuAction("Reset size and input") { gui.appSettings.reset(app) })
    }
}

/**
 * The slim bar along the bottom of a window on the phone: the keyboard
 * button, the title, the button for [onLeaveFullscreen] and the menu. While
 * [typingRow] is set (the extra keys row, while typing), it shows that in
 * their place.
 */
@Composable
fun WindowBar(
    title: String,
    onKeyboard: (() -> Unit)?,
    typingRow: (@Composable () -> Unit)?,
    menu: () -> List<MenuAction>,
    onLeaveFullscreen: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    if (typingRow != null) {
        Box(Modifier.fillMaxWidth().background(colors.surfaceContainer)) { typingRow() }
        return
    }
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().height(BAR_HEIGHT.dp).background(colors.surfaceContainer),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (onKeyboard != null) BarButton("Keyboard", { guard("window bar: keyboard") { onKeyboard() } }) { BarGlyph { keyboardOutlineGlyph(it) } }
        Text(
            title,
            color = colors.onSurface,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = if (onKeyboard != null) 2.dp else 16.dp, end = 8.dp)
        )
        if (onLeaveFullscreen != null) {
            BarButton(EXIT_FULL_SCREEN, { guard("window bar: full screen") { onLeaveFullscreen() } }) {
                BarGlyph { exitFullscreenGlyph(it) }
            }
        }
        Box {
            BarButton("Window menu", { open = true }) { BarGlyph { menuGlyph(it) } }
            PagedMenu(open, onDismiss = { open = false }, items = menu)
        }
    }
}

/** A [glyph] with a touch target the bar's full height. */
@Composable
private fun BarButton(description: String, onClick: () -> Unit, glyph: @Composable () -> Unit) {
    Box(
        Modifier.height(BAR_HEIGHT.dp).semantics { contentDescription = description }.clickable(onClick = onClick).padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center
    ) {
        glyph()
    }
}

@Composable
private fun BarGlyph(draw: DrawScope.(Color) -> Unit) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(20.dp)) { draw(color) }
}

const val BAR_HEIGHT = 44
