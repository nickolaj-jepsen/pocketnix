package dev.nickolaj.pocketnix.ui.shell

/** What stands over a page's live view, or in its place. */
enum class Cover {
    NONE,
    STILL,

    /** The window's name, for want of a still. */
    CARD
}

/** How far a page's live view has come, from opening until it's let go. */
class PageLife {
    /** Names the view that is live, so that what an earlier one still says can be told apart. */
    var generation = 0
        private set
    var live = false
        private set

    /** It has its first picture. */
    var drawn = false
        private set

    /** It's to be let go once its still is there. */
    val leaving: Boolean get() = leave != null

    // It took too long to draw: better what it has than a cover that never goes.
    private var overdue = false
    private var leave: Int? = null
    private var leaves = 0

    /** The live view stands under a cover until it draws. */
    val waiting: Boolean get() = live && !drawn && !overdue

    /** A live view is made. Returns its [generation]. */
    fun open(): Int {
        close()
        live = true
        return generation
    }

    /** View [generation] has its first picture. False when that changes nothing. */
    fun drew(generation: Int): Boolean {
        if (!live || drawn || generation != this.generation) return false
        drawn = true
        return true
    }

    /** The wait for the first picture is over. False when that changes nothing. */
    fun timedOut(): Boolean {
        if (!waiting) return false
        overdue = true
        return true
    }

    /** It's to go. Returns what [left] takes once its still is there. */
    fun leave(): Int = (++leaves).also { leave = it }

    /** It's wanted again before it left. */
    fun stay() {
        leave = null
    }

    /** Whether the view is to be let go, now that the wait [leave] began is over. */
    fun left(leave: Int): Boolean = live && this.leave == leave

    fun close() {
        generation++
        live = false
        drawn = false
        overdue = false
        leave = null
    }

    fun cover(still: Boolean): Cover = when {
        live && !waiting -> Cover.NONE
        still -> Cover.STILL
        else -> Cover.CARD
    }
}
