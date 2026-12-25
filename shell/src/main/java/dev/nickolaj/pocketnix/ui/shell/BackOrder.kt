package dev.nickolaj.pocketnix.ui.shell

/** What Android's Back and a swipe down on the bar do in the shell. Menus and dialogs have windows of their own, which get it before. */
object BackOrder {
    enum class Step {
        /** Nothing is left to do, as after it ended a text selection. */
        DONE,

        /** Closes the list of the pages. */
        CLOSE_LIST,
        HIDE_KEYBOARD,
        CLOSE_OVERVIEW,

        /** Hides the bar that was swiped in over a page with the whole screen. */
        HIDE_BAR,

        /** The page in front gives back the whole screen. */
        LEAVE_FULLSCREEN,

        /** To the page the person was at before. */
        PREVIOUS,

        /** The app goes to the background. */
        LEAVE
    }

    /**
     * The step for one Back, where [before] tells whether there's a [Strip.before]. [endSelection] is the focused page's, and [keyboard] whether
     * it's up and Back closes it: Android draws the button as doing that, while the gesture passes it by.
     */
    fun step(before: Boolean, list: Boolean, overview: Boolean, fullscreen: Boolean, keyboard: Boolean, endSelection: () -> Boolean): Step = when {
        list -> Step.CLOSE_LIST
        endSelection() -> Step.DONE
        keyboard -> Step.HIDE_KEYBOARD
        overview -> Step.CLOSE_OVERVIEW
        fullscreen -> Step.LEAVE_FULLSCREEN
        before -> Step.PREVIOUS
        else -> Step.LEAVE
    }

    /** The step for a swipe down on the bar, which puts away what stands nearest to it. Never leaves the page. */
    fun swipeDown(overview: Boolean, barRevealed: Boolean, keyboard: Boolean): Step = when {
        keyboard -> Step.HIDE_KEYBOARD
        overview -> Step.CLOSE_OVERVIEW
        barRevealed -> Step.HIDE_BAR
        else -> Step.DONE
    }
}
