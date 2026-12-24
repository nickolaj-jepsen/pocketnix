package dev.nickolaj.pocketnix.ui.shell

/** The phone's keyboard, as Android's insets and their animations tell of it: the room it takes, in pixels. */
internal class KeyboardRoom {
    /** Its height now, on its way in or out too. */
    var now = 0
        private set

    /** Its height once it's at rest. */
    var target = 0
        private set

    /** Its height when it was last open. */
    var open = 0
        private set

    // Android can drop an animation without a word of its end, so a newer one takes its place here.
    private var motion: Any? = null
    private var hiding = false

    /** It's up, or on its way in or out. */
    val typing: Boolean get() = now > 0 || target > 0

    /** It's up or on its way in, and nobody asked to hide it. */
    val stays: Boolean get() = target > 0 && !hiding

    /** What the page in front is laid out for; null on the keyboard's way, when the page is left as it is. One being [hidden] takes nothing any more. */
    val taken: Int?
        get() = when {
            hiding -> 0
            motion == null -> target
            else -> null
        }

    fun insets(height: Int) {
        target = height
        if (height > 0) open = height
        if (motion == null) settle()
    }

    /** Animation [m] of it is about to begin. */
    fun begins(m: Any) {
        motion = m
    }

    /** A frame of its animation; false for one that's over. */
    fun moves(height: Int): Boolean {
        if (motion == null) return false
        now = height
        return true
    }

    /** Animation [m] ended; whether the keyboard rests now. */
    fun ends(m: Any): Boolean {
        if (m !== motion) return false
        rest()
        return true
    }

    /** Android was asked to hide it. */
    fun hidden() {
        hiding = true
    }

    /** It's where it was going, whether or not Android tells. */
    fun rest() {
        motion = null
        settle()
    }

    private fun settle() {
        now = target
        hiding = false
    }
}
