package dev.nickolaj.pocketnix.coreui

/**
 * What a finger on an extra key comes to, in the key's own pixels. Sliding off the key cancels it for good. Up is the
 * way to the popup key: there the finger may leave the key, and far enough it has chosen the popup, wherever it goes then.
 */
internal class KeyTouch(
    private val width: Float,
    private val height: Float,
    private val downY: Float,
    /** Whether it has a popup key. */
    private val popup: Boolean,
    /** How far up chooses the popup key. */
    private val swipe: Float,
    /** How far past its sides a finger is still on the key. */
    private val slackX: Float,
    /** The same past its top and bottom. */
    private val slackY: Float
) {
    enum class Key { ITSELF, POPUP }

    private var repeated = false
    private var swiped = false
    private var cancelled = false
    private var above = false

    /** Whether holding on may repeat the key. */
    val holds: Boolean get() = !swiped && !cancelled && !above

    /** The key was sent for being held, so lifting sends nothing more. */
    fun repeated() {
        repeated = true
    }

    fun cancel() {
        cancelled = true
    }

    fun moved(x: Float, y: Float) {
        if (swiped || cancelled) return
        val swipes = popup && !repeated
        above = y < -slackY
        when {
            swipes && downY - y > swipe -> swiped = true
            x < -slackX || x > width + slackX || y > height + slackY || (above && !swipes) -> cancelled = true
        }
    }

    /** What to send now that the finger is up, or null for nothing. */
    fun lifted(): Key? = when {
        cancelled || repeated -> null
        swiped -> Key.POPUP
        above -> null
        else -> Key.ITSELF
    }
}
