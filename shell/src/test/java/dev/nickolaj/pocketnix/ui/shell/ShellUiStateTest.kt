package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellUiStateTest {
    private val first = Focus.On(ColumnId(1))
    private val second = Focus.On(ColumnId(2))

    @Test
    fun overviewSavesTypingAndRestoresItOnlyWhenLandingOnAPage() {
        val opened = ShellUiState().setOverview(open = true, to = first, frontAt = first, frontFullscreen = false, keyboardStays = true)
        assertTrue(opened.overview)
        assertTrue(opened.typed)
        assertFalse(opened.list)

        val closed = opened.setOverview(open = false, to = first, frontAt = first, frontFullscreen = false, keyboardStays = false)
        assertFalse(closed.overview)
        assertTrue(closed.typed)

        val (landed, restore) = closed.landed(first, hasPage = true, pageKeepsKeyboard = true, keyboardStays = false)
        assertTrue(restore)
        assertFalse(landed.typed)
        assertTrue(landed.returning)
        assertNull(landed.returnsTo)

        val (launcherLanded, launcherRestore) = closed.landed(Focus.Launcher, hasPage = false, pageKeepsKeyboard = false, keyboardStays = false)
        assertFalse(launcherRestore)
        assertFalse(launcherLanded.typed)
    }

    @Test
    fun closingOverviewFromSearchMarksSearchLeftUntilZoomEnds() {
        val searching = ShellUiState(overview = true)
            .insetsChanged(previousTarget = 0, newTarget = 400)
        assertTrue(searching.searching)

        val closed = searching.setOverview(open = false, to = first, frontAt = first, frontFullscreen = false, keyboardStays = false)
        assertFalse(closed.searching)
        assertTrue(closed.searchLeft)
        assertTrue(closed.zoomUpdated(zoomOut = true).searchLeft)
        assertFalse(closed.zoomUpdated(zoomOut = false).searchLeft)
    }

    @Test
    fun fullscreenBarRevealResetsOnPageChangeExitOrTouchExploration() {
        val revealed = ShellUiState(revealed = true)
        assertFalse(revealed.frontChanged(sameAt = false, fullscreen = true).revealed)
        assertFalse(revealed.frontChanged(sameAt = true, fullscreen = false).revealed)
        assertTrue(revealed.frontChanged(sameAt = true, fullscreen = true).revealed)

        val explored = revealed.setTouchExploration(true)
        assertTrue(explored.exploring)
        assertFalse(explored.revealed)
        assertTrue(explored.barStays)
    }

    @Test
    fun leavingFullscreenPageInOverviewToAnotherPageRevealsBar() {
        val open = ShellUiState(overview = true)
        val same = open.setOverview(open = false, to = first, frontAt = first, frontFullscreen = true, keyboardStays = false)
        assertFalse(same.revealed)
        val other = open.setOverview(open = false, to = second, frontAt = first, frontFullscreen = true, keyboardStays = false)
        assertTrue(other.revealed)
    }

    @Test
    fun backReturnsKeyboardOnlyToItsTargetPage() {
        val state = ShellUiState().setReturnsTo(first)
        val (other, otherRestore) = state.landed(second, hasPage = true, pageKeepsKeyboard = true, keyboardStays = false)
        assertFalse(otherRestore)
        assertNull(other.returnsTo)

        val (target, targetRestore) = state.landed(first, hasPage = true, pageKeepsKeyboard = true, keyboardStays = false)
        assertTrue(targetRestore)
        assertTrue(target.returning)
    }

    @Test
    fun theMenuGoesWithItsPageOrItsBarAndStaysWhenTheKeyboardGoes() {
        val s = ShellUiState(menu = true)
        assertFalse(s.frontChanged(sameAt = false, fullscreen = false).menu)
        assertTrue("the same page, in the full screen or not", s.frontChanged(sameAt = true, fullscreen = false).menu)
        assertFalse(s.chromeUpdated(barVisible = false).menu)
        assertTrue(s.chromeUpdated(barVisible = true).menu)
        assertTrue(s.insetsChanged(previousTarget = 300, newTarget = 0).menu)
    }

    @Test
    fun hidingBarClosesListAndInsetsEndReturning() {
        val s = ShellUiState(list = true, returning = true)
        assertFalse(s.chromeUpdated(barVisible = false).list)
        assertTrue(s.chromeUpdated(barVisible = true).list)
        assertFalse(s.insetsChanged(previousTarget = 0, newTarget = 300).returning)
        assertEquals(false, s.hideKeyboardRequested().returning)
    }
}
