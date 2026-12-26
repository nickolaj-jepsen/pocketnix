package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellLayoutTest {
    private fun chrome(page: Boolean = true, keys: Boolean = page, fullscreen: Boolean = false, overview: Boolean = false, barStays: Boolean = false, typing: Boolean = false) = shellChrome(page, keys, fullscreen, overview, barStays, typing)

    @Test
    fun aPageHasTheBarAndItsKeyboardButton() {
        assertEquals(ShellChrome(bar = true, keys = false, keyboard = true), chrome())
    }

    @Test
    fun theBarHasThePagesKeysWhileThePersonTypes() {
        assertTrue(chrome(typing = true).keys)
        assertFalse("the launcher has none", chrome(page = false, typing = true).keys)
        assertFalse("nor has the overview", chrome(overview = true, typing = true).keys)
        assertFalse("nor a page that takes none", chrome(keys = false, typing = true).keys)
    }

    @Test
    fun aFullScreenPageShowsTheBarOnlyWhenItIsAskedFor() {
        assertFalse(chrome(fullscreen = true).bar)
        assertFalse("without keys for it", chrome(keys = false, fullscreen = true, typing = true).bar)
        assertTrue(chrome(fullscreen = true, barStays = true).bar)
        assertTrue(chrome(fullscreen = true, overview = true).bar)
    }

    @Test
    fun overAFullScreenPageTheBarComesAndGoesWithTheKeyboard() {
        assertTrue(chrome(fullscreen = true, typing = true).bar)
        assertTrue(chrome(fullscreen = true, typing = true).passing)
        assertFalse("one that stays is there without it", chrome(fullscreen = true, barStays = true, typing = true).passing)
        assertFalse(chrome(typing = true).passing)
    }

    @Test
    fun theBarOverAFullScreenPageHasTheWayOut() {
        assertTrue(chrome(fullscreen = true, barStays = true).exit)
        assertFalse(chrome().exit)
        assertFalse("the overview has no page in front", chrome(fullscreen = true, overview = true).exit)
    }

    @Test
    fun whereNoPageTakesTextTheButtonOnlyClosesTheKeyboard() {
        assertFalse(chrome(page = false).keyboard)
        assertTrue(chrome(page = false, typing = true).keyboard)
        assertFalse(chrome(overview = true).keyboard)
        assertTrue(chrome(overview = true, typing = true).keyboard)
    }

    @Test
    fun withoutAKeyboardTheBarStandsOnItsGapAndTheFooterBelowTheScreen() {
        assertEquals(Lift(bar = 0, footer = -50), lift(ime = 0, open = 900, footer = 150, gap = 100))
        assertEquals("before the first keyboard", Lift(bar = 0, footer = 100), lift(ime = 0, open = 0, footer = 0, gap = 100))
    }

    @Test
    fun onAnOpenKeyboardStandsTheFooterAndOnThatTheBar() {
        assertEquals(Lift(bar = 950, footer = 900), lift(ime = 900, open = 900, footer = 150, gap = 100))
    }

    @Test
    fun theFooterComesInWithTheKeyboard() {
        assertEquals(Lift(bar = 425, footer = 375), lift(ime = 450, open = 900, footer = 150, gap = 100))
    }

    @Test
    fun aBarThatHasNoPlaceWithoutTheKeyboardComesUpFromBelowTheScreen() {
        assertEquals(-268, lift(ime = 0, open = 900, footer = 0, gap = 100, below = 268).bar)
        assertEquals(216, lift(ime = 450, open = 900, footer = 0, gap = 100, below = 268).bar)
        assertEquals("up, it's where any is", 800, lift(ime = 900, open = 900, footer = 0, gap = 100, below = 268).bar)
    }

    @Test
    fun thePageEndsWhereTheBarBegins() {
        // Of a screen 2000 high, with a bar of 168 over a gap of 100.
        val place = 2000 - 168 - 100
        assertEquals(2000 - 168 - 100 - 950, place - coveredHeight(ime = 900, over = 150, under = 100))
    }

    @Test
    fun aFullScreenPageUnderABarThatStaysEndsWhereAnyOtherDoes() {
        val normal = Sides(top = 50, bottom = 100)
        val full = Sides(top = 30, bottom = 10)
        assertEquals(100, freeUnder(fullscreen = false, barStays = false, normal, full))
        assertEquals(10, freeUnder(fullscreen = true, barStays = false, normal, full))
        assertEquals(100, freeUnder(fullscreen = true, barStays = true, normal, full))
    }

    @Test
    fun theListStandsOnTheBarWhereverThatIs() {
        val pad = Sides(left = 10, top = 50, right = 20, bottom = 100)
        assertEquals(ListPlace(left = 10, right = 20, bottom = 268, height = 1682), listPlace(2000, pad, bar = 268, ime = 0, density = 2f))
        assertEquals("over the keyboard", ListPlace(left = 10, right = 20, bottom = 1200, height = 750), listPlace(2000, pad, bar = 1200, ime = 900, density = 2f))
    }

    @Test
    fun theListMakesRoomOverTheBarAndWhatIsBehindItIsDimmedThereToo() {
        val pad = Sides(top = 50, bottom = 100)
        assertEquals(ListPlace(bottom = 268, height = 1554, clear = 128), listPlace(2000, pad, bar = 268, ime = 0, density = 2f, clear = 128))
        assertEquals("which never takes it off the bar", ListPlace(bottom = 268, height = 354, clear = 128), listPlace(800, pad, bar = 268, ime = 0, density = 2f, clear = 128))
    }

    @Test
    fun onALowScreenTheListCoversTheBar() {
        val pad = Sides(top = 50, bottom = 100)
        assertEquals("and makes no room", ListPlace(bottom = 500, height = 450), listPlace(1000, pad, bar = 800, ime = 500, density = 2f, clear = 128))
        assertEquals("down to the keyboard", ListPlace(bottom = 500, height = 450), listPlace(1000, pad, bar = 800, ime = 500, density = 2f))
        assertEquals("or to Android's own bar", ListPlace(bottom = 100, height = 350), listPlace(500, pad, bar = 268, ime = 0, density = 2f))
    }

    @Test
    fun theOverviewPutsItsCardsInTheMiddleOfTheRoomOverThePane() {
        // 712 high: cards of 427, a caption of 34 and a pane of 156 leave 95.
        assertEquals(OverviewPlan(cards = 81, pane = 508), overviewPlan(712, 1f))
    }

    @Test
    fun thePaneComesOutFromUnderThePagesAndIsFaintUntilTheOverviewWouldOpen() {
        assertFalse(paneLook(overview = false, searching = false, StripZoom(bottom = 700), top = 500).shown)
        assertEquals(PaneLook(shown = true, strong = false, hidden = 150), paneLook(overview = false, searching = false, StripZoom(bottom = 650, out = true), top = 500))
        assertEquals(PaneLook(shown = true, strong = true, hidden = 100), paneLook(overview = false, searching = false, StripZoom(bottom = 600, out = true, leansOut = true), top = 500))
        assertEquals(PaneLook(shown = true, strong = true, hidden = 0), paneLook(overview = true, searching = false, StripZoom(bottom = 490, out = true, leansOut = true), top = 500))
    }

    @Test
    fun thePaneLiesOverThePagesWhileItIsSearched() {
        assertEquals(PaneLook(shown = true, strong = true, hidden = 0), paneLook(overview = true, searching = true, StripZoom(bottom = 500, out = true, leansOut = true), top = 0))
    }

    @Test
    fun aLowScreenStillHasRoomForTheCaptions() {
        assertEquals(OverviewPlan(cards = 68, pane = 428), overviewPlan(600, 2f))
    }
}
