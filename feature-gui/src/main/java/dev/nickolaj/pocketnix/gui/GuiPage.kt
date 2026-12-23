package dev.nickolaj.pocketnix.gui

import android.graphics.Bitmap
import android.view.View
import androidx.compose.runtime.Composable
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.PageFlags
import dev.nickolaj.pocketnix.coreui.PageView

/** A guest window, or the whole desktop, as a page of the shell's strip: [window], from [gui]'s [GuiBackend.pageView], with the extra keys [keys] draws. */
internal class GuiPage(private val gui: GuiBackend, private val window: PageWindow, private val keys: @Composable (WindowSurface) -> Unit) : PageView {
    private val id = window.windowId
    private var covered = 0
    private var released = false

    override val view: View get() = window.view

    override val footer: @Composable () -> Unit = { window.surface?.let { keys(it) } }

    override val keepsKeyboard: Boolean get() = gui.typing(id)

    override fun flags(f: PageFlags) = whileOpen("flags") { window.flags(f) }

    override fun covered(px: Int) = whileOpen("keyboard") {
        if (px == covered) return@whileOpen
        covered = px
        window.view.setPadding(0, 0, 0, px)
        val surface = window.surface ?: return@whileOpen
        surface.keyboardHeight = px
        if (px == 0) surface.ime.keyboardHidden()
    }

    override fun still(scale: Float, done: (Bitmap?) -> Unit) = if (released) done(null) else gui.still(window, scale, done)

    override fun toggleKeyboard() = whileOpen("keyboard button") { window.surface?.ime?.toggleKeyboard() }

    // A selection in the window is its client's.
    override fun endSelection(): Boolean = false

    override fun release() = whileOpen("release") {
        released = true
        gui.release(window.view)
    }

    private inline fun whileOpen(what: String, block: () -> Unit) {
        if (!released) guard("page of window ${id.u}: $what", block)
    }
}
