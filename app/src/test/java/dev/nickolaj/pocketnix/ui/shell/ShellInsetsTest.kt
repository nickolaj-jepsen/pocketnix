package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Test

/** At density 3. */
class ShellInsetsTest {
    private val buttons = SystemInsets(statusBars = Sides(top = 90), navigationBars = Sides(bottom = 144), mandatoryGestures = Sides(top = 90, bottom = 144))
    private val gestures = SystemInsets(statusBars = Sides(top = 90), navigationBars = Sides(bottom = 72), systemGestures = Sides(left = 90, right = 90, bottom = 144), mandatoryGestures = Sides(top = 90, bottom = 144))

    private fun insets(system: SystemInsets, fullscreen: Boolean = false, edges: Boolean = true) = shellInsets(system, 3f, fullscreen, edges)

    @Test
    fun theButtonsStayInTheirOwnRoom() {
        assertEquals(ShellInsets(Sides(top = 90, bottom = 144), hideBars = false, edges = true), insets(buttons))
    }

    @Test
    fun withGesturesTheBarShowsAndTheEdgesAreAndroids() {
        // The gesture area's 144 px count for no more than 32 dp.
        assertEquals(ShellInsets(Sides(top = 90, bottom = 96), hideBars = false, edges = false), insets(gestures))
    }

    @Test
    fun aGestureAtOneSideOnlyIsNotGestureNavigation() {
        assertEquals(true, insets(buttons.copy(systemGestures = Sides(right = 90))).edges)
    }

    @Test
    fun theEdgesSettingLeavesThemToThePage() {
        assertEquals(false, insets(buttons, edges = false).edges)
    }

    @Test
    fun inLandscapeButtonsAndCutoutTakeTheirSides() {
        val i = insets(SystemInsets(statusBars = Sides(top = 60), navigationBars = Sides(right = 144), cutout = Sides(left = 100)))
        assertEquals(Sides(left = 100, top = 60, right = 144, bottom = 0), i.padding)
        assertEquals(false, i.hideBars)
    }

    @Test
    fun fullScreenHidesTheBarsAndLeavesOnlyTheCutout() {
        for (system in listOf(gestures, buttons)) {
            val i = insets(system.copy(cutout = Sides(top = 80)), fullscreen = true)
            assertEquals(Sides(top = 80), i.padding)
            assertEquals(true, i.hideBars)
        }
    }

    @Test
    fun theKeyboardCoversWhatItReachesOverThePadding() {
        assertEquals(900, coveredHeight(ime = 1000, footer = 150, under = 250))
        assertEquals("closed", 150, coveredHeight(ime = 0, footer = 150, under = 250))
        assertEquals("lower than the padding", 0, coveredHeight(ime = 100, footer = 0, under = 250))
    }
}
