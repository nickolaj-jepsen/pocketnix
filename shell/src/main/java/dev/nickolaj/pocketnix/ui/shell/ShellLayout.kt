package dev.nickolaj.pocketnix.ui.shell

import kotlin.math.roundToInt

/** What stands on the strip. */
internal data class ShellChrome(
    val bar: Boolean,
    /** The bar has the keys of the page in front, with the page's footer under it. */
    val keys: Boolean,
    /** The bar's keyboard button. */
    val keyboard: Boolean,
    /** The page in front has the whole screen, which the bar is to have a way out of. */
    val exit: Boolean = false,
    /** The bar is there only for as long as the keyboard, and comes and goes with it. */
    val passing: Boolean = false
)

/**
 * [page] is false for the launcher, whose text fields open the keyboard by themselves: a button there only closes it. [keys]
 * is whether the page takes any. [barStays] is a bar over a [fullscreen] page, swiped in or kept for a screen reader, and
 * [typing] a keyboard that's up or on its way in or out.
 */
internal fun shellChrome(page: Boolean, keys: Boolean, fullscreen: Boolean, overview: Boolean, barStays: Boolean, typing: Boolean): ShellChrome {
    val stands = !fullscreen || overview || barStays
    val types = page && keys && typing && !overview
    return ShellChrome(
        bar = stands || types,
        keys = types,
        keyboard = typing || (page && !overview),
        exit = fullscreen && !overview,
        passing = types && !stands
    )
}

/** How far up the bar and the footer stand from their place at the screen's bottom, in pixels. A footer below it has a negative one. */
internal data class Lift(val bar: Int, val footer: Int)

/**
 * The footer stands on the keyboard and the bar on the footer. [ime] is how far the keyboard is in now, of [open]; the footer
 * comes in with it, and so does a bar that's [below] its place without it. The bar keeps [gap] free under it, which both of
 * them may cover.
 */
internal fun lift(ime: Int, open: Int, footer: Int, gap: Int, below: Int = 0): Lift {
    val part = if (open > 0) (ime.toFloat() / open).coerceIn(0f, 1f) else 0f
    val shown = (footer * part).roundToInt()
    val base = maxOf(ime, gap)
    return Lift(bar = base - gap + shown - (below * (1 - part)).roundToInt(), footer = base + shown - footer)
}

/** What's free below the page in front and the bar for the keyboard to cover: [coveredHeight]'s. Under a bar that stays, a [fullscreen] page ends where any other does. */
internal fun freeUnder(fullscreen: Boolean, barStays: Boolean, normal: Sides, full: Sides): Int = if (fullscreen && !barStays) full.bottom else normal.bottom

/**
 * Where the list of pages is, in pixels: between the shell's sides, its lower edge [clear] over [bottom], which is over the
 * shell's, and at most [height] high. What's behind the list is dimmed down to [bottom].
 */
internal data class ListPlace(val left: Int = 0, val right: Int = 0, val bottom: Int = 0, val height: Int = 0, val clear: Int = 0)

/**
 * The list stands on the bar, whose top is [bar] over the lower edge of a shell [height] high. Where that leaves less than
 * [LIST_LEAST_DP] under [pad]'s top, as in landscape with the keyboard open, it covers the bar and stands on [ime], the keyboard.
 * On the bar it leaves [clear] free, for what else stands there.
 */
internal fun listPlace(height: Int, pad: Sides, bar: Int, ime: Int, density: Float, clear: Int = 0): ListPlace {
    val room = height - pad.top
    val onBar = room - bar >= LIST_LEAST_DP * density
    val bottom = if (onBar) bar else maxOf(ime, pad.bottom)
    val free = if (onBar) clear else 0
    return ListPlace(pad.left, pad.right, bottom, (room - bottom - free).coerceAtLeast(0), free)
}

/** The list's last row and three pages, with what's around them. */
private const val LIST_LEAST_DP = 232

/** Where the overview has its parts, in pixels below the top of the pages' place. */
internal data class OverviewPlan(
    /** The zoomed pages' top: [StripView.overviewTop]. */
    val cards: Int,
    /** What stands under them begins here. */
    val pane: Int
)

/** The cards stand in the middle of what's left over the pane, in a pages' place [height] pixels high. */
internal fun overviewPlan(height: Int, density: Float, multiHost: Boolean = false): OverviewPlan {
    val cards = (height * StripGeometry.OVERVIEW_ZOOM).roundToInt()
    val caption = (StripCaptions.ROOM_DP * density).roundToInt()
    val left = (height - cards - caption - (PANE_DP * density).roundToInt()).coerceAtLeast(0)
    val extraTop = if (multiHost) {
        val bottomReserve = (WORKSPACE_BOTTOM_DP * density).roundToInt()
        maxOf(left - bottomReserve, left / 2).coerceAtMost(left)
    } else {
        left / 2
    }
    val top = caption + extraTop
    return OverviewPlan(top, top + cards)
}

/** How the strip's pages stand between the shell and the overview. */
data class StripZoom(
    /** Their lower edge, in pixels below the strip's top. */
    val bottom: Int = 0,
    /** They're smaller than at full size. */
    val out: Boolean = false,
    /** [StripMotion.leansOut]. */
    val leansOut: Boolean = false
)

/** How the overview's pane is drawn: [strong] or faint, and without its upper [hidden] pixels. */
internal data class PaneLook(val shown: Boolean, val strong: Boolean, val hidden: Int)

/** The pane, whose top is at [top], comes out from under the pages, faint until letting go would open the overview. [searching], it lies over them. */
internal fun paneLook(overview: Boolean, searching: Boolean, zoom: StripZoom, top: Int) = PaneLook(
    shown = overview || zoom.out,
    strong = zoom.leansOut,
    hidden = if (searching) 0 else (zoom.bottom - top).coerceAtLeast(0)
)

/** The search field and a row of apps. */
internal const val PANE_DP = 156

/** Room kept under the zoomed cards for a peeking next workspace pill when several hosts exist. */
private const val WORKSPACE_BOTTOM_DP = 44
