package dev.nickolaj.pocketnix.ui.shell

import kotlin.math.roundToInt

/** What stands on the strip. */
internal data class ShellChrome(
    val bar: Boolean,
    /** The extra keys of the page in front. */
    val footer: Boolean,
    /** The bar's keyboard button. */
    val keyboard: Boolean
)

/**
 * [page] is false for the launcher, whose text fields open the keyboard by themselves: a button there only closes it.
 * [revealed] is a bar swiped in over a [fullscreen] page, and [typing] a keyboard that's up or on its way in or out.
 */
internal fun shellChrome(page: Boolean, fullscreen: Boolean, overview: Boolean, revealed: Boolean, typing: Boolean) = ShellChrome(
    bar = !fullscreen || overview || revealed,
    footer = page && typing && !overview,
    keyboard = typing || (page && !overview)
)

/** How far up the bar and the footer stand from their place at the screen's bottom, in pixels. A footer below it has a negative one. */
internal data class Lift(val bar: Int, val footer: Int)

/**
 * The footer stands on the keyboard and the bar on the footer. [ime] is how far the keyboard is in now, of [open]; the footer
 * comes in with it. The bar keeps [gap] free under it, which both of them may cover.
 */
internal fun lift(ime: Int, open: Int, footer: Int, gap: Int): Lift {
    val part = if (open > 0) (ime.toFloat() / open).coerceIn(0f, 1f) else 0f
    val shown = (footer * part).roundToInt()
    val base = maxOf(ime, gap)
    return Lift(bar = base - gap + shown, footer = base + shown - footer)
}

/** Where the overview has its parts, in pixels below the top of the pages' place. */
internal data class OverviewPlan(
    /** The zoomed pages' top: [StripView.overviewTop]. */
    val cards: Int,
    /** What stands under them begins here. */
    val pane: Int
)

/** The cards stand in the middle of what's left over the pane, in a pages' place [height] pixels high. */
internal fun overviewPlan(height: Int, density: Float): OverviewPlan {
    val cards = (height * StripGeometry.OVERVIEW_ZOOM).roundToInt()
    val caption = (CAPTION_DP * density).roundToInt()
    val left = height - cards - caption - (PANE_DP * density).roundToInt()
    val top = caption + left.coerceAtLeast(0) / 2
    return OverviewPlan(top, top + cards)
}

/** A page's icon and title over it, with their distance. */
private const val CAPTION_DP = 34

/** The search field and a row of apps. */
private const val PANE_DP = 156
