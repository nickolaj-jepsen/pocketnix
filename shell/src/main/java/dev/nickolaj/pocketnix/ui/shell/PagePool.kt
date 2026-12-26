package dev.nickolaj.pocketnix.ui.shell

import android.content.Context
import android.graphics.Bitmap
import android.view.View
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.coreui.PageFlags
import dev.nickolaj.pocketnix.coreui.WindowIcons

/**
 * Owns the strip's [PageHolder] pool, [StillCache], and the re-entrant [plan] loop that assigns live views,
 * visibility/focus flags, and accessibility reach to each page.
 */
internal class PagePool(
    private val context: Context,
    launcher: View,
    private val density: Float,
    private var colors: ShellColors,
    private val addView: (PageHolder) -> Unit,
    private val removeView: (PageHolder) -> Unit,
    private val onLifted: () -> Unit,
    private val onFullscreen: (WindowKey, Boolean) -> Unit,
    private val onPick: (Focus) -> Unit,
    private val onClose: (WindowKey) -> Unit,
    private val onRemoved: (PageHolder) -> Unit,
    private val onPlanned: () -> Unit,
    private val stills: StillCache<WindowKey, Bitmap> = StillCache(),
    private val icons: WindowIcons? = null
) {
    private val holders = HashMap<WindowKey, PageHolder>()
    private val owner = Owner()
    val launcherHolder = PageHolder(context, null, density, colors, owner, launcher)

    var pages: List<PageHolder> = emptyList()
        private set

    private var planning = false
    private var planAgain = false
    private var released = false

    private inner class Owner : PageHolder.Owner {
        override fun changed() = planLast()

        override fun still(key: WindowKey) = stills[key]

        override fun keep(key: WindowKey, still: Bitmap) {
            for (k in stills.put(key, still)) holders[k]?.refresh()
        }

        override fun fullscreen(key: WindowKey, on: Boolean) = onFullscreen(key, on)

        override fun picked(page: PageHolder) {
            lastStops.getOrNull(pages.indexOf(page))?.let(onPick)
        }

        override fun close(page: PageHolder) {
            page.key?.let(onClose)
        }
    }

    private var lastStops: List<Focus> = emptyList()
    private var lastInputs: () -> PlanArgs? = { null }

    data class PlanArgs(
        val stops: List<Focus>,
        val rested: Int,
        val position: Float,
        val target: Int?,
        val moving: Boolean,
        val overview: Boolean,
        val zoom: Float,
        val draggingKept: Boolean,
        val stripFullscreen: Set<WindowKey>,
        val started: Boolean,
        val onScreen: (Int) -> Boolean
    )

    fun bindPlanner(provider: () -> PlanArgs?) {
        lastInputs = provider
    }

    fun paint(c: ShellColors) {
        colors = c
        launcherHolder.paint(c)
        for (h in holders.values) h.paint(c)
    }

    /**
     * Ensures a holder exists for each shown window in [next] and removes holders for windows that left. A window whose entry
     * has another page loses its live view and its still, and [plan] opens the new one.
     */
    fun sync(next: Strip, entries: Map<WindowKey, WindowEntry>) {
        lastStops = next.stops
        val keys = next.shown.mapNotNull { it.current?.key }
        for (key in holders.keys - keys.toSet()) {
            val gone = holders.remove(key) ?: continue
            onRemoved(gone)
            gone.drop()
            gone.stopLift()
            removeView(gone)
            stills.remove(key)
        }
        pages = keys.map { key ->
            holders.getOrPut(key) { PageHolder(context, key, density, colors, owner, icons = icons).also(::added) }.also { take(it, key, entries[key]) }
        } + launcherHolder
        if (launcherHolder.parent == null) added(launcherHolder)
    }

    private fun take(page: PageHolder, key: WindowKey, entry: WindowEntry?) {
        val other = page.hasOther(entry)
        page.entry = entry
        if (!other) return
        // Before the drop, which covers the page with it.
        stills.remove(key)
        page.failed = false
        page.drop()
    }

    private fun added(page: PageHolder) {
        page.onLifted = onLifted
        addView(page)
    }

    /** Gives the pages the live views and flags that [pagePlan] selects, looping on re-entrant changes. */
    fun plan() = planLast()

    private fun planLast() {
        planAgain = true
        if (planning || released || pages.isEmpty()) return
        planning = true
        try {
            while (planAgain) {
                planAgain = false
                val args = lastInputs() ?: break
                lastStops = args.stops
                planOnce(args)
            }
        } finally {
            planning = false
        }
        onPlanned()
    }

    private fun planOnce(args: PlanArgs) {
        // A page that asks for the screen as it opens leads to [show], and so to other pages.
        val snapshot = pages

        fun indexes(which: (PageHolder) -> Boolean): Set<Int> = snapshot.indices.filterTo(LinkedHashSet()) { which(snapshot[it]) }

        val guests = indexes { it.key?.kind == WindowKind.WINDOW || it.key?.kind == WindowKind.DESKTOP }
        val live = indexes { it.live }
        // The one in front has it once the strip rests, along with its size.
        val fullscreen = indexes { it.full || (it !== snapshot[args.rested] && it.key != null && it.key in args.stripFullscreen) }
        val wanted = pagePlan(
            PageInputs(
                count = snapshot.size,
                settled = args.rested,
                position = args.position,
                target = args.target,
                moving = args.moving,
                overview = args.overview,
                zoomed = args.zoom < 1f,
                kept = args.draggingKept,
                guests = guests,
                warm = live,
                drawn = indexes { it.drawn },
                fullscreen = fullscreen,
                started = args.started
            )
        )
        val launcher = snapshot.lastIndex
        val steps = pageSteps(wanted.keys.filter { it != launcher && !snapshot[it].failed }, live - launcher, indexes { it.leaving }, guests, args.started)
        for (i in steps.stay) snapshot[i].stay()
        for ((i, p) in snapshot.withIndex()) {
            if (i !in wanted) p.failed = false
            p.reach = when {
                args.overview -> if (args.onScreen(i)) PageHolder.Reach.CARD else PageHolder.Reach.HIDDEN
                i == args.rested -> PageHolder.Reach.PAGE
                else -> PageHolder.Reach.HIDDEN
            }
        }
        // What loses the focus hears it before what gets it.
        val flags = snapshot.withIndex().associate { (i, p) -> p to (wanted[i] ?: PageFlags(fullscreen = i in fullscreen)) }
        for ((p, f) in flags) if (!f.focused) p.flags(f)
        for (i in steps.leave) snapshot[i].leave()
        for (i in steps.open) {
            if (snapshot !== pages) return
            snapshot[i].open()
            snapshot[i].flags(flags.getValue(snapshot[i]))
        }
        for ((p, f) in flags) if (f.focused) p.flags(f)
    }

    fun trim(started: Boolean, rested: Int) {
        stills.clear()
        for ((i, p) in pages.withIndex()) if (!started && i != rested) p.drop()
        for (h in holders.values) h.refresh()
    }

    fun dispose() {
        released = true
        for (p in pages) p.stopLift()
        for (h in holders.values) h.drop()
        stills.clear()
    }
}
