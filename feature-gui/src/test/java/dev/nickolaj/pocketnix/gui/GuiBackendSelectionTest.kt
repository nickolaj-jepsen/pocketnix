package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.agent.Wire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuiBackendSelectionTest {
    private val both = mapOf(Wire.FEATURE_GUI to 2, Wire.FEATURE_VIDEO to 1)
    private val waylandOnly = mapOf(Wire.FEATURE_GUI to 2)
    private val videoOnly = mapOf(Wire.FEATURE_VIDEO to 1)

    @Test
    fun theKnobPicksAmongTheAdvertised() {
        assertEquals("video", GuiBackends.choose("video", both))
        assertEquals("wayland", GuiBackends.choose("wayland", both))
    }

    @Test
    fun anUnadvertisedBackendFallsBackToWayland() {
        assertEquals("wayland", GuiBackends.choose("video", waylandOnly))
    }

    @Test
    fun aLegacyAgentHasNoVideo() {
        assertEquals("wayland", GuiBackends.choose("video", null))
    }

    @Test
    fun aVideoOnlyGuestIsNoDeadEnd() {
        assertEquals("video", GuiBackends.choose("wayland", videoOnly))
    }

    @Test
    fun anUnknownValueIsWayland() {
        assertEquals("wayland", GuiBackends.choose("mirror", both))
    }

    @Test
    fun theKnobShowsWithAChoiceOrNoFeaturesSeen() {
        assertTrue(GuiBackends.offersChoice(both))
        assertTrue(GuiBackends.offersChoice(null))
        assertFalse(GuiBackends.offersChoice(waylandOnly))
        assertFalse(GuiBackends.offersChoice(videoOnly))
    }
}
