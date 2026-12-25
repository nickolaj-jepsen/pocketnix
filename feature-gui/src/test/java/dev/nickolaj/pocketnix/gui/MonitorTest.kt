package dev.nickolaj.pocketnix.gui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorTest {
    private fun monitor(width: Int, height: Int) = Monitor(displayId = 2, width = width, height = height, refresh = 60000, product = "")

    @Test
    fun aMonitorUnder2160LinesHasScaleOne() {
        for ((w, h) in listOf(1920 to 1080, 2560 to 1440, 3440 to 1440)) assertEquals("$w x $h", 1f, monitor(w, h).scale, 0f)
    }

    @Test
    fun a4kMonitorHasScaleTwo() {
        assertEquals(2f, monitor(3840, 2160).scale, 0f)
    }

    @Test
    fun aPortraitMonitorIsMeasuredByItsShorterSide() {
        assertEquals(1f, monitor(1440, 2560).scale, 0f)
        assertEquals(2f, monitor(2160, 3840).scale, 0f)
    }

    @Test
    fun aMonitorPastTheLargestBufferIsNotUsable() {
        assertTrue(monitor(3840, 2160).usable)
        assertFalse(monitor(7680, 4320).usable)
        assertFalse("no size yet", monitor(0, 0).usable)
    }

    @Test
    fun theTrackpadGetsFasterWithTheMonitorsResolution() {
        assertEquals(1.5f, TrackpadFeel.on(monitor(1920, 1080), 3f).speed, 0f)
        assertEquals(3f, TrackpadFeel.on(monitor(3840, 2160), 3f).speed, 0f)
        assertEquals("never slower than on the phone", 1.5f, TrackpadFeel.on(monitor(1280, 720), 3f).speed, 0f)
    }

    @Test
    fun aFingerScrollsTheMonitorByLogicalPixels() {
        assertEquals(0.5f, TrackpadFeel.on(monitor(1920, 1080), 2f).scroll, 0f)
        assertEquals(1f, TrackpadFeel.on(monitor(3840, 2160), 2f).scroll, 0f)
    }
}
