package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.coreui.PageFlags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PagePlanTest {
    private val all = (0..9).toSet()

    /** At rest on page 4 of 10, everything drawn. */
    private val rest = PageInputs(count = 10, settled = 4, position = 4f, drawn = all)

    private fun PageInputs.warm() = pagePlan(this).keys
    private fun PageInputs.visible() = pagePlan(this).filterValues { it.visible }.keys
    private fun PageInputs.focused() = pagePlan(this).filterValues { it.focused }.keys

    @Test
    fun atRestThePageAndItsNeighboursAreWarm() {
        assertEquals(setOf(3, 4, 5), rest.warm())
        assertEquals(setOf(0, 1), rest.copy(settled = 0, position = 0f).warm())
        assertEquals(setOf(8, 9), rest.copy(settled = 9, position = 9f).warm())
    }

    @Test
    fun aSettledNeighbourIsHidden() {
        assertEquals(mapOf(3 to PageFlags(), 4 to PageFlags(focused = true, visible = true), 5 to PageFlags()), pagePlan(rest))
    }

    @Test
    fun everyWarmPageIsVisibleInMotion() {
        assertEquals(setOf(3, 4, 5), rest.copy(moving = true, position = 4.3f).visible())
    }

    @Test
    fun aPageThatHasNotDrawnIsVisible() {
        assertEquals(setOf(4, 5), rest.copy(drawn = all - 5).visible())
    }

    @Test
    fun theFocusStaysOnTheSettledPageInMotion() {
        assertEquals(setOf(4), rest.copy(moving = true, position = 5.8f, target = 6).focused())
    }

    @Test
    fun nothingIsFocusedInTheOverview() {
        val i = rest.copy(overview = true)
        assertEquals(emptySet<Int>(), i.focused())
        assertEquals(setOf(3, 4, 5), i.visible())
    }

    @Test
    fun aClosingOverviewGivesTheFocusOnlyToThePageItGoesTo() {
        val closing = rest.copy(zoomed = true, moving = true)
        assertEquals(setOf(4), closing.copy(target = 4).focused())
        assertEquals(emptySet<Int>(), closing.copy(target = 6).focused())
        assertEquals("caught by a finger", emptySet<Int>(), closing.focused())
    }

    @Test
    fun aPageShrunkUnderAFingerKeepsTheFocusItHad() {
        val held = rest.copy(zoomed = true, moving = true, position = 4.6f)
        assertEquals(setOf(4), held.copy(kept = true).focused())
        assertEquals("let go into the overview", emptySet<Int>(), held.copy(kept = false, overview = true, target = 5).focused())
        assertEquals("let go to another page", emptySet<Int>(), held.copy(kept = false, target = 5).focused())
    }

    @Test
    fun aStoppedActivityShowsNothingAndKeepsTheFocus() {
        val i = rest.copy(started = false, moving = true, drawn = emptySet())
        assertEquals(rest.focused(), i.focused())
        assertEquals(emptySet<Int>(), i.visible())
        assertEquals(setOf(3, 4, 5), i.warm())
    }

    @Test
    fun aLongFlingWarmsWhereItLandsAndNotWhatItPasses() {
        assertEquals(setOf(0, 7, 8, 9), rest.copy(settled = 0, position = 2f, moving = true, target = 8).warm())
    }

    @Test
    fun atMostThreeGuestWindowsAreWarmAndTheLandingOnesFirst() {
        val i = rest.copy(settled = 0, position = 2f, moving = true, target = 8, guests = all)
        assertEquals(setOf(0, 8, 9), i.warm())
    }

    @Test
    fun terminalsDoNotCountAsGuestWindows() {
        val i = rest.copy(settled = 0, position = 2f, moving = true, target = 8, guests = all - 0)
        assertEquals(setOf(0, 7, 8, 9), i.warm())
    }

    @Test
    fun aWarmPageIsLetGoOnlyAtRest() {
        val i = rest.copy(position = 4.6f, moving = true, warm = setOf(3, 4, 5))
        assertTrue(3 in i.warm())
        assertEquals(setOf(4, 5, 6), rest.copy(settled = 5, position = 5f, warm = setOf(3, 4, 5, 6)).warm())
    }

    @Test
    fun aWarmGuestWindowGivesWayToTheCapInMotion() {
        assertEquals(setOf(4, 5, 6), rest.copy(position = 4.6f, moving = true, warm = setOf(3, 4, 5), guests = all).warm())
    }

    @Test
    fun aWindowStaysInFullScreenWhileAnotherPageIsInFront() {
        assertEquals(setOf(3), pagePlan(rest.copy(fullscreen = setOf(3))).filterValues { it.fullscreen }.keys)
    }

    @Test
    fun aStripWithoutPagesHasNoneWarm() {
        assertEquals(emptySet<Int>(), PageInputs(count = 0, settled = 0, position = 0f).warm())
    }

    @Test
    fun thePlanNamesTheLandingPageFirst() {
        assertEquals(8, rest.copy(settled = 0, position = 2f, moving = true, target = 8).warm().first())
    }

    @Test
    fun pagesOpenInTheOrderTheyAreNeeded() {
        assertEquals(PageSteps(open = listOf(5, 4, 6)), pageSteps(listOf(5, 4, 6), live = emptySet(), leaving = emptySet(), guests = all))
    }

    @Test
    fun aGuestWindowWaitsUntilALeavingOneIsGone() {
        val wanted = listOf(5, 6, 4)
        assertEquals(PageSteps(leave = listOf(3)), pageSteps(wanted, live = setOf(3, 4, 5), leaving = emptySet(), guests = all))
        assertEquals(PageSteps(), pageSteps(wanted, live = setOf(3, 4, 5), leaving = setOf(3), guests = all))
        assertEquals(PageSteps(open = listOf(6)), pageSteps(wanted, live = setOf(4, 5), leaving = emptySet(), guests = all))
    }

    @Test
    fun ofTwoGuestWindowsForOnePlaceTheMoreNeededOpens() {
        assertEquals(listOf(8), pageSteps(listOf(8, 9, 0), live = setOf(0, 1), leaving = setOf(1), guests = all).open)
    }

    @Test
    fun aTerminalOpensBesideThreeGuestWindows() {
        assertEquals(listOf(6), pageSteps(listOf(5, 6, 4), live = setOf(3, 4, 5), leaving = setOf(3), guests = all - 6).open)
    }

    @Test
    fun aLeavingPageThatIsWantedAgainStays() {
        assertEquals(PageSteps(stay = listOf(3)), pageSteps(listOf(4, 3, 5), live = setOf(3, 4, 5), leaving = setOf(3), guests = all))
    }

    @Test
    fun aStoppedActivityOpensNothingButLetsGo() {
        assertEquals(PageSteps(leave = listOf(1)), pageSteps(listOf(4, 5), live = setOf(1, 4), leaving = emptySet(), guests = all, started = false))
    }
}
