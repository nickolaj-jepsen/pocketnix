package dev.nickolaj.pocketnix.ui.shell

data class Sides(val left: Int = 0, val top: Int = 0, val right: Int = 0, val bottom: Int = 0)

/** Android's insets, in pixels. The bars' and gestures' are read ignoring visibility, as the shell hides the bars over a page with the whole screen. */
data class SystemInsets(
    val statusBars: Sides = Sides(),
    val navigationBars: Sides = Sides(),
    val systemGestures: Sides = Sides(),
    val mandatoryGestures: Sides = Sides(),
    val cutout: Sides = Sides()
) {
    /** Back is a gesture at the sides. With buttons Android has none there. */
    val backGesture: Boolean get() = systemGestures.left > 0 && systemGestures.right > 0
}

/** What the shell does with Android's bars and edges. */
data class ShellInsets(
    /** Between the shell's sides and what it shows: the strip at the top, the bar at the bottom. */
    val padding: Sides,
    /** Android's own bars are hidden. It has no Back gesture without them. */
    val hideBars: Boolean,
    /** A swipe from a side moves the strip. */
    val edges: Boolean
)

/** [fullscreen] is the settled page's, [edges] the edges' setting, which has no say where Android's Back is a gesture there. */
fun shellInsets(system: SystemInsets, density: Float, fullscreen: Boolean, edges: Boolean): ShellInsets {
    val cutout = system.cutout
    val bars = system.navigationBars
    val padding = if (fullscreen) {
        cutout
    } else {
        Sides(
            left = maxOf(bars.left, cutout.left),
            top = maxOf(system.statusBars.top, cutout.top),
            right = maxOf(bars.right, cutout.right),
            bottom = maxOf(bars.bottom, minOf(system.mandatoryGestures.bottom, (MAX_GESTURE_STRIP_DP * density).toInt()), cutout.bottom)
        )
    }
    return ShellInsets(padding, hideBars = fullscreen, edges = edges && !system.backGesture)
}

/**
 * How much of the settled page's bottom is taken by the keyboard and what stands on it, of which [over] would cover the page.
 * [under] is what's free below the page and the bar for the keyboard to cover: the padding. The bar goes up with them.
 */
fun coveredHeight(ime: Int, over: Int, under: Int): Int = (ime - under).coerceAtLeast(0) + over

/** The area Android keeps for its gesture can be taller than the strip the gap is to keep clear of. */
private const val MAX_GESTURE_STRIP_DP = 32
