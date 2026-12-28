package dev.nickolaj.pocketnix.coreui

import android.content.Context
import android.graphics.Bitmap
import android.view.View
import androidx.compose.runtime.Composable
import dev.nickolaj.pocketnix.agent.GuestConfig
import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.guard
import kotlinx.coroutines.flow.StateFlow

/** A [dev.nickolaj.pocketnix.core.WindowEntry]'s page in the shell's strip. [open] makes its live view; the strip keeps at most one open. */
class ShellPage(val open: (Context, PageHost) -> PageView) : FeatureContent

/** What the strip tells a page about itself. */
data class PageFlags(
    /** It's the one the person works in. No other page may take the view focus, or show or hide the keyboard. */
    val focused: Boolean = false,
    /** It's on screen, or has yet to draw: a guest draws nothing for a window it's told is hidden. */
    val visible: Boolean = false,
    val fullscreen: Boolean = false
)

/** The keys a page takes from the bar while the person types. */
class PageKeys(
    val modifiers: Modifiers,
    /** Has the module's own keys. */
    val config: StateFlow<GuestConfig?>,
    private val type: (String) -> Unit
) {
    /** Types the key with [ExtraKeys]' [name], with the [modifiers] that are on and Shift if [shifted]; a modifier's own is tapped. */
    fun press(name: String, shifted: Boolean = false) = guard("key $name") {
        if (shifted) modifiers.hold(Modifier.SHIFT, Modifiers.Holder.PRESS)
        try {
            type(name)
        } finally {
            if (shifted) modifiers.letGo(Modifier.SHIFT, Modifiers.Holder.PRESS)
        }
    }
}

/** A page's live view. The strip sizes, moves and scales [view], and a page never reads insets itself. Main thread only. */
interface PageView {
    val view: View

    /** Null on a page that takes none, over which the bar stays as it is while someone types. */
    val keys: PageKeys?

    /** Goes between the bar and the keyboard while the page is focused and takes keys. */
    val footer: @Composable () -> Unit

    /** An open keyboard stays open when the strip lands on this page. */
    val keepsKeyboard: Boolean

    /** A swipe from the screen's side moves the strip; false on a page that is dragged on from its very edges, as a trackpad is. */
    val edgeSwipes: Boolean get() = true

    fun flags(f: PageFlags)

    /** The lowest [px] of [view] are covered by the keyboard and what stands on it. */
    fun covered(px: Int)

    /** Banners lie over the highest [px] of [view], and stay there. Nothing on a page that they may cover. */
    fun coveredAbove(px: Int) {}

    /** Hands over a picture of the page at [scale], on the main thread; null when there's none to take. */
    fun still(scale: Float, done: (Bitmap?) -> Unit)

    fun toggleKeyboard()

    /** The keyboard went away, by any means. [covered] needn't change with it. */
    fun keyboardHidden() {}

    /** The person put the keyboard away, from a menu too, which has the window focus: it doesn't come back with that. */
    fun keyboardDismissed() {}

    /** Opens the keyboard again on the focused page, where someone was typing before the overview. Nothing on a page whose program decides about it. */
    fun showKeyboard() {}

    /** Ends a text selection; false when there was none. Also true for a Back that the page's program had already, as a mouse's button. */
    fun endSelection(): Boolean

    /** Lets go of what the page shows, which another page may then take. Can be called again. */
    fun release()
}

/** What a page tells the strip. Main thread only. */
interface PageHost {
    /** The page has its first picture on screen. */
    fun drawn()

    /** The window asks to have the whole screen, or to give it back. */
    fun fullscreen(on: Boolean)
}
