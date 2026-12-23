package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.coreui.PageFlags
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** What decides which pages have a live view. Pages are indexes in [Strip.stops]. */
data class PageInputs(
    val count: Int,
    /** The page the strip last came to rest on. */
    val settled: Int,
    val position: Float,
    /** [StripMotion.target]. */
    val target: Int? = null,
    val moving: Boolean = false,
    val overview: Boolean = false,
    /** The pages are smaller than at rest outside the overview: it's open, or closing. */
    val zoomed: Boolean = false,
    /** A finger holds the strip, and the settled page had the focus when it came. */
    val kept: Boolean = false,
    /** The pages of guest windows, whose buffers are what limits how many can live. */
    val guests: Set<Int> = emptySet(),
    /** The pages that have a live view now. */
    val warm: Set<Int> = emptySet(),
    /** Those of [warm] that have their first picture. */
    val drawn: Set<Int> = emptySet(),
    /** The pages whose windows are in full screen, which only the settled one has the room for. */
    val fullscreen: Set<Int> = emptySet(),
    /** The activity is started. */
    val started: Boolean = true
)

/** The pages that are to have a live view, the most needed first, and what each is told. A page that isn't in it is let go. */
fun pagePlan(i: PageInputs): Map<Int, PageFlags> = warmPages(i).associateWith { page ->
    PageFlags(
        // Out of the overview to another page, the old one mustn't have the focus back on the way. Under a finger it keeps
        // the one it has, as that may come back: losing it ends a terminal's selection.
        // Also while the activity is stopped: it would come back as a landing, which takes the keyboard and the composer's focus.
        focused = page == i.settled && !i.overview && (!i.zoomed || i.kept || i.target == page),
        visible = i.started && (page == i.settled || i.moving || i.overview || page !in i.drawn),
        // Also out of sight: an app told otherwise leaves full screen for good.
        fullscreen = page in i.fullscreen
    )
}

private fun warmPages(i: PageInputs): Set<Int> {
    val landing = i.target ?: if (i.moving) i.position.roundToInt() else i.settled
    // Pages a fling only passes show their stills.
    val passing = abs(landing - i.position) > PASSING
    val wanted = buildList {
        add(landing)
        add(i.settled)
        if (i.moving && !passing) {
            add(floor(i.position).toInt())
            add(ceil(i.position).toInt())
        }
        add(landing + 1)
        add(landing - 1)
        // Letting one go takes a still, which would cost the motion a frame.
        if (i.moving) addAll(i.warm.sortedBy { abs(it - i.position) })
    }
    val warm = LinkedHashSet<Int>()
    for (page in wanted) {
        if (page in 0 until i.count && (page !in i.guests || warm.count { it in i.guests } < MAX_GUEST_PAGES)) warm += page
    }
    return warm
}

/** A full-screen guest window's buffers take tens of megabytes, and the app's process may hold the VM. */
const val MAX_GUEST_PAGES = 3

private const val PASSING = 1.5f

/** What takes the live pages one step towards a [pagePlan]. */
data class PageSteps(
    /** To be let go once they've handed over a still. */
    val leave: List<Int> = emptyList(),
    /** Were leaving, and are wanted again. */
    val stay: List<Int> = emptyList(),
    /** To be given a live view now, in this order. */
    val open: List<Int> = emptyList()
)

/**
 * The next step for the pages [wanted], the most needed first. [leaving] are those of [live] that still have to hand over
 * their still: they hold their buffers until then, so a guest window over [MAX_GUEST_PAGES] waits for one of them to be gone.
 */
fun pageSteps(wanted: Collection<Int>, live: Set<Int>, leaving: Set<Int>, guests: Set<Int>, started: Boolean = true): PageSteps {
    var room = MAX_GUEST_PAGES - live.count { it in guests }
    val open = if (started) wanted.filter { it !in live && (it !in guests || room-- > 0) } else emptyList()
    return PageSteps(live.filter { it !in wanted && it !in leaving }, leaving.filter { it in wanted }, open)
}
