package dev.nickolaj.pocketnix.ui.shell

/**
 * Pure overlay and keyboard-restoration state for [ShellRoot]. All transitions are total and side-effect free so
 * tricky interactions (keyboard restore across overview/search/Back, fullscreen bar reveal, touch exploration)
 * are tested on the JVM.
 */
internal data class ShellUiState(
    val overview: Boolean = false,
    val searching: Boolean = false,
    val list: Boolean = false,
    /** The bar's menu is open, whether or not the bar has keys: the keyboard can come or go under it. */
    val menu: Boolean = false,
    /** The bar was swiped in over a fullscreen page. */
    val revealed: Boolean = false,
    /** A screen reader owns touch exploration, so fullscreen keeps the bar visible. */
    val exploring: Boolean = false,
    /** The keyboard was up when the overview opened and should return on landing. */
    val typed: Boolean = false,
    /** The keyboard was asked to return and Android hasn't reported it yet. */
    val returning: Boolean = false,
    /** The page a Back is heading to when the keyboard should return there. */
    val returnsTo: Focus? = null,
    /** The overview closed from search, which covered the pages: hide the pane immediately. */
    val searchLeft: Boolean = false,
    /** Letting go of the strip now would open the overview, or it is open. */
    val leansOut: Boolean = false,
    /** Letting go of the bar now would hide the keyboard. */
    val hides: Boolean = false
) {
    /** Whether the keyboard is up on a page, or will be. */
    fun typing(keyboardStays: Boolean): Boolean = typed || returning || keyboardStays

    /** Fullscreen keeps its bar when swiped in or under touch exploration. */
    val barStays: Boolean get() = revealed || exploring

    fun setList(open: Boolean): ShellUiState = if (list == open) this else copy(list = open)

    fun setMenu(open: Boolean): ShellUiState = if (menu == open) this else copy(menu = open)

    fun setTouchExploration(enabled: Boolean): ShellUiState = copy(
        exploring = enabled,
        // Under touch exploration the bar stands below the page, not floating over it.
        revealed = if (enabled) false else revealed
    )

    fun setRevealed(on: Boolean): ShellUiState = if (revealed == on) this else copy(revealed = on)

    fun setHides(on: Boolean): ShellUiState = if (hides == on) this else copy(hides = on)

    fun setLeansOut(on: Boolean): ShellUiState = if (leansOut == on) this else copy(leansOut = on)

    fun setReturnsTo(target: Focus?): ShellUiState = copy(returnsTo = target)

    /** The menu has the entries of the page it opened on. */
    fun frontChanged(sameAt: Boolean, fullscreen: Boolean): ShellUiState = copy(revealed = revealed && sameAt && fullscreen, menu = menu && sameAt)

    fun hideKeyboardRequested(): ShellUiState = copy(returning = false)

    fun insetsChanged(previousTarget: Int, newTarget: Int): ShellUiState {
        val stillReturning = if (newTarget > 0) false else returning
        val nowSearching = newTarget > 0 && (searching || (overview && previousTarget == 0))
        return copy(returning = stillReturning, searching = nowSearching)
    }

    /** Transitions overview open/closed, computing whether the bar should float during the flight. */
    fun setOverview(
        open: Boolean,
        to: Focus,
        frontAt: Focus?,
        frontFullscreen: Boolean,
        keyboardStays: Boolean
    ): ShellUiState {
        val closedList = setList(false)
        if (closedList.overview == open) return closedList
        return closedList.copy(
            typed = if (open) closedList.typing(keyboardStays) else closedList.typed,
            overview = open,
            searchLeft = closedList.searching,
            searching = false,
            // Off to another page, the bar stays while the strip flies from one with the whole screen.
            revealed = !open && frontFullscreen && frontAt != null && frontAt != to
        )
    }

    /**
     * Handles the strip landing on [at] at full size. Returns the updated state and whether the page
     * should be asked to show its keyboard.
     */
    fun landed(at: Focus, hasPage: Boolean, pageKeepsKeyboard: Boolean, keyboardStays: Boolean): Pair<ShellUiState, Boolean> {
        val restore = hasPage && (typed || at == returnsTo)
        val next = copy(
            typed = false,
            returnsTo = null,
            returning = if (restore) pageKeepsKeyboard && !keyboardStays else returning
        )
        return next to restore
    }

    fun zoomUpdated(zoomOut: Boolean): ShellUiState = if (!overview && !zoomOut && searchLeft) copy(searchLeft = false) else this

    fun chromeUpdated(barVisible: Boolean): ShellUiState = if (!barVisible && (list || menu)) copy(list = false, menu = false) else this
}
