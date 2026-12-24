package dev.nickolaj.pocketnix.coreui

import android.content.Context
import android.graphics.Bitmap
import android.view.View
import androidx.compose.runtime.Composable
import dev.nickolaj.pocketnix.core.FeatureContent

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

/** A page's live view. The strip sizes, moves and scales [view], and a page never reads insets itself. Main thread only. */
interface PageView {
    val view: View

    /** Goes between the page and the keyboard, or the bar, while the page is focused. */
    val footer: @Composable () -> Unit

    /** An open keyboard stays open when the strip lands on this page. */
    val keepsKeyboard: Boolean

    fun flags(f: PageFlags)

    /** The lowest [px] of [view] are covered by the keyboard and what stands on it. */
    fun covered(px: Int)

    /** Hands over a picture of the page at [scale], on the main thread; null when there's none to take. */
    fun still(scale: Float, done: (Bitmap?) -> Unit)

    fun toggleKeyboard()

    /** Opens the keyboard again on the focused page, where someone was typing before the overview. Nothing on a page whose program decides about it. */
    fun showKeyboard() {}

    /** Ends a text selection; false when there was none. */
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
