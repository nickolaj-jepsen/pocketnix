package dev.nickolaj.pocketnix.gui

import android.graphics.Bitmap
import android.view.View
import androidx.compose.runtime.Composable
import dev.nickolaj.pocketnix.agent.GuestConfig
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.PageFlags
import dev.nickolaj.pocketnix.coreui.PageKeys
import dev.nickolaj.pocketnix.coreui.PageView
import kotlinx.coroutines.flow.StateFlow

/** A guest window, or the whole desktop, as a page of the strip: [window], from [gui]'s [GuiBackend.pageView]. [config] has the module's keys. */
internal class GuiPage(private val gui: GuiBackend, private val window: PageWindow, config: StateFlow<GuestConfig?>) : PageView {
    private val id = window.windowId
    private var covered = 0
    private var released = false

    override val view: View get() = window.view

    override val keys: PageKeys? = window.surface?.ime?.let { PageKeys(it.modifiers, config, it::extraKey) }

    override val footer: @Composable () -> Unit = {}

    override val keepsKeyboard: Boolean get() = gui.typing(id)

    override val edgeSwipes: Boolean get() = window.edgeSwipes

    override fun flags(f: PageFlags) = whileOpen("flags") { window.flags(f) }

    override fun covered(px: Int) = whileOpen("keyboard") {
        if (px == covered) return@whileOpen
        covered = px
        window.view.setPadding(0, 0, 0, px)
        window.surface?.keyboardHeight = px
    }

    override fun still(scale: Float, done: (Bitmap?) -> Unit) = if (released) done(null) else gui.still(window, scale, done)

    override fun toggleKeyboard() = whileOpen("keyboard button") { window.surface?.ime?.toggleKeyboard() }

    override fun keyboardHidden() = whileOpen("the keyboard gone") { window.surface?.ime?.keyboardHidden() }

    override fun keyboardDismissed() = whileOpen("the keyboard put away") { window.surface?.ime?.keyboardDismissed() }

    // A selection in the window is its client's.
    override fun endSelection(): Boolean = window.surface?.input?.mouseBack?.hadBack() == true

    override fun release() = whileOpen("release") {
        released = true
        gui.release(window.view)
    }

    private inline fun whileOpen(what: String, block: () -> Unit) {
        if (!released) guard("page of window ${id.u}: $what", block)
    }
}
