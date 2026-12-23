package dev.nickolaj.pocketnix.ui.shell

/** What Android's Back does in the shell. Menus and dialogs have windows of their own, which get it before. */
object BackOrder {
    enum class Step {
        /** It ended a text selection; nothing is left to do. */
        DONE,
        HIDE_KEYBOARD,
        CLOSE_OVERVIEW,

        /** Hides the bar that was swiped in over a page with the whole screen. */
        HIDE_BAR,
        PREVIOUS,

        /** The app goes to the background. */
        LEAVE
    }

    /**
     * The step for one Back on page [index] of [Strip.stops]. [endSelection] is the focused page's, and [keyboard] whether
     * it's up and Back closes it: Android draws the button as doing that, while the gesture passes it by.
     */
    fun step(index: Int, overview: Boolean, barRevealed: Boolean, keyboard: Boolean, endSelection: () -> Boolean): Step = when {
        endSelection() -> Step.DONE
        keyboard -> Step.HIDE_KEYBOARD
        overview -> Step.CLOSE_OVERVIEW
        barRevealed -> Step.HIDE_BAR
        index > 0 -> Step.PREVIOUS
        else -> Step.LEAVE
    }
}
