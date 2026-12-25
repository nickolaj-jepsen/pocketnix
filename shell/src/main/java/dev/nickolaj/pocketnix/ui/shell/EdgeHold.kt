package dev.nickolaj.pocketnix.ui.shell

/**
 * Keeps the events of a touch that begins at the strip's edge from the page until it's known whose it is. A page that heard the
 * start of a swipe would act on it: a guest's program closes its popup at a touch beside it. One touch at a time, in pixels.
 * [page] is the live view that a touch would go to at the moment; null while none would get it.
 */
class EdgeHold<E>(density: Float, private val page: () -> Any?) {
    private val edge = EdgeGesture(density)
    private val held = ArrayList<E>()
    private var began: Any? = null

    val holding: Boolean get() = held.isNotEmpty()

    /** The touch under way is the strip's, and no page has heard of it. */
    var swipe = false
        private set

    /** What was handed on last is nobody's: its page went, or the strip left it, and what stands there wasn't touched. */
    var lost = false
        private set

    /** A touch begins with [e]; whether it's held. For the rest see [EdgeGesture.down]. */
    fun down(e: E, x: Float, y: Float, width: Float, finger: Boolean, enabled: Boolean): Boolean {
        drop()
        swipe = false
        lost = false
        began = page()
        edge.down(x, y, width, finger, enabled)
        if (edge.waiting) held += e
        return holding
    }

    /** The finger moved, with [e]. Like [end], gives what is to be handed on now, the oldest first: nothing for as long as it's held. */
    fun move(e: E, x: Float, y: Float): List<E> {
        swipe = edge.move(x, y)
        if (!swipe && edge.waiting) {
            held += e
            return emptyList()
        }
        return end(e)
    }

    /** The touch is the page's, unless it's a [swipe] or [lost]: with [e] the finger went up or a second one came, and without one its time is up. */
    fun end(e: E? = null): List<E> {
        lost = !swipe && page() !== began
        return drop() + listOfNotNull(e)
    }

    /** Forgets the touch, which was taken away. Gives what nobody is to hear of. */
    fun drop(): List<E> = held.toList().also {
        held.clear()
        began = null
        edge.stop()
    }

    companion object {
        /** The longest a touch is held, in milliseconds: long enough for a swipe to show, too short to notice on a press. */
        const val LONGEST_MS = 100L
    }
}
