package dev.nickolaj.pocketnix.gui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.PagedMenu

const val MOVE_TO_TAB = "Move to a terminal tab"
const val MOVE_TO_SHELL = "Move to shell"
const val MOVE_OUT = "Move to its own window"
const val POP_OUT = "Pop out"
const val SHOW_ON_MONITOR = "Show on monitor"
const val SHOW_ON_PHONE = "Show on phone"
const val FULL_SCREEN = "Full screen"
const val LEAVE_FULL_SCREEN = "Leave full screen"

/**
 * Window [id]'s menu (docs/gui.md, Window controls): its app's settings and
 * zoom, then [extra] and Close, which does [close]. Read when the menu opens;
 * settings apply to every open window of the app at once. [onMonitor] leaves
 * the settings and zoom out: they're the phone's.
 */
fun windowMenu(
    gui: GuiBackend,
    id: Int,
    extra: List<MenuAction>,
    onMonitor: Boolean = false,
    close: () -> Unit = { gui.requestClose(id) }
): List<MenuAction> = (if (onMonitor) emptyList() else phoneSettings(gui, id)) + extra + MenuAction("Close", run = close)

/**
 * Window [id]'s menu on a page of the shell's strip, whose bar has the
 * keyboard's button: [newWindow] of its app, null where there's none to
 * start, then [windowMenu] with where it shows.
 */
internal fun stripWindowMenu(gui: GuiBackend, id: Int, newWindow: (() -> Unit)?, close: () -> Unit): List<MenuAction> {
    val full = gui.fullscreen(id)
    val where = buildList {
        add(MenuAction(if (full) LEAVE_FULL_SCREEN else FULL_SCREEN) { gui.setFullscreen(id, !full) })
        if (gui.canMoveOut) add(MenuAction(POP_OUT) { gui.move(id, "") })
        if (gui.canShowOnMonitor) add(MenuAction(SHOW_ON_MONITOR) { gui.showOnMonitor(id) })
    }
    return listOfNotNull(newWindow?.let { MenuAction("New window", run = it) }) + windowMenu(gui, id, where, close = close)
}

/** Takes window [id] from a task of its own to the main screen: to the shell, or without it to one of the running terminals [targets]. */
internal fun moveIn(gui: GuiSession, id: Int, targets: List<WindowTarget>): MenuAction = if (gui.shell) {
    MenuAction(MOVE_TO_SHELL) { gui.popIn(id) }
} else {
    MenuAction(
        MOVE_TO_TAB,
        enabled = targets.isNotEmpty(),
        children = targets.map { t ->
            val tab = t.agentId
            MenuAction(t.title) { gui.move(id, tab) }
        }
    )
}

private fun phoneSettings(gui: GuiBackend, id: Int): List<MenuAction> {
    val app = gui.appKey(id)
    val choice = gui.appSettings.of(app)
    val surface = gui.surfaceOf(id)
    return buildList {
        add(
            MenuAction(
                "Size: ${choice.size.label}",
                children = SizePreset.entries.map { p ->
                    MenuAction(checked(p == choice.size, p.label)) { gui.appSettings.setSize(app, p) }
                }
            )
        )
        add(
            MenuAction(
                "Input: ${choice.input.label}",
                children = InputMode.entries.map { m ->
                    // A client without wl_touch gets Pointer mode instead (gui-protocol.md, Touch).
                    val label = if (m == InputMode.TOUCH && !gui.hasTouch(id)) "${m.label} (this app has no touch)" else m.label
                    MenuAction(checked(m == choice.input, label)) { gui.appSettings.setInput(app, m) }
                }
            )
        )
        // Pinch and pan are pocketnix's in the other modes; in Touch mode they're the app's unless this is on.
        if (surface != null && choice.input == InputMode.TOUCH) {
            add(MenuAction(checked(surface.zooming, "Zoom")) { surface.zooming = !surface.zooming })
        }
        if (surface != null && surface.zoom.zoomed) {
            add(
                MenuAction("Reset zoom") {
                    surface.zooming = false
                    surface.resetZoom()
                }
            )
        }
        if (choice.overridden) add(MenuAction("Reset to config") { gui.appSettings.reset(app) })
    }
}

private fun checked(on: Boolean, label: String) = if (on) "✓ $label" else label

/**
 * The slim bar along the bottom of a window on the phone: the keyboard
 * button, the title and the menu. While [typingRow] is set (the extra keys
 * row, while typing), it shows that in their place.
 */
@Composable
fun WindowBar(
    title: String,
    onKeyboard: (() -> Unit)?,
    typingRow: (@Composable () -> Unit)?,
    menu: () -> List<MenuAction>,
    onMenu: (open: Boolean) -> Unit = {}
) {
    if (typingRow != null) {
        Box(Modifier.fillMaxWidth().background(BAR_BACKGROUND)) { typingRow() }
        return
    }
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().height(BAR_HEIGHT.dp).background(BAR_BACKGROUND),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (onKeyboard != null) BarButton("⌨", "Keyboard") { guard("window bar: keyboard") { onKeyboard() } }
        Text(
            title,
            color = BAR_TEXT,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = if (onKeyboard != null) 2.dp else 16.dp, end = 8.dp)
        )
        Box {
            BarButton("⋮", "Window menu") {
                open = true
                onMenu(true)
            }
            PagedMenu(open, onDismiss = {
                open = false
                onMenu(false)
            }, items = menu)
        }
    }
}

/** A glyph with a touch target the bar's full height. */
@Composable
private fun BarButton(glyph: String, description: String, onClick: () -> Unit) {
    Box(
        Modifier.height(BAR_HEIGHT.dp).semantics { contentDescription = description }.clickable(onClick = onClick).padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(glyph, color = BAR_TEXT, fontSize = 18.sp)
    }
}

const val BAR_HEIGHT = 36
internal val BAR_BACKGROUND = Color(0xff1e1e1e)
internal val BAR_TEXT = Color(0xffdddddd)
