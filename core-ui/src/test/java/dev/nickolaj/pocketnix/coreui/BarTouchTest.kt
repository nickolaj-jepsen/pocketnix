package dev.nickolaj.pocketnix.coreui

import dev.nickolaj.pocketnix.agent.ExtraKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BarTouchTest {
    private fun rest(name: String, popup: String? = null) = rest(ExtraKey(name, popup, null))

    @Test
    fun aTouchIsTheBarsUntilTheKeyUnderItNeedsIt() {
        val touch = BarTouch { true }
        touch.begins()
        assertFalse(touch.onKey || touch.taken)
        var repeats = false
        touch.began { repeats }
        assertTrue(touch.onKey)
        assertFalse(touch.taken)
        repeats = true
        assertTrue(touch.taken)
        touch.begins()
        assertFalse("the next one is on none", touch.onKey || touch.taken)
    }

    @Test
    fun aHeldKeyRepeatsButForTheOnesThatWouldDoHarm() {
        assertEquals(Rest.Repeats, rest("DEL"))
        assertEquals(Rest.Repeats, rest("~"))
        assertEquals(Rest.Waits, rest("ENTER"))
        assertEquals(Rest.Waits, rest("ESC"))
    }

    @Test
    fun aHeldTabGoesTheOtherWay() {
        assertEquals(Rest.Sends("TAB", shifted = true), rest("TAB"))
    }

    @Test
    fun aHeldKeyWithAPopupSendsThat() {
        assertEquals(Rest.Sends("\\"), rest("/", popup = "\\"))
    }

    @Test
    fun aHeldModifierIsOnForAsLong() {
        assertEquals(Rest.Holds(Modifier.ALT), rest("ALT", popup = "x"))
    }

    @Test
    fun theFingerPointsAtTheArrowItWentTowards() {
        assertNull(arrowTowards(9f, -9f, 14f))
        assertEquals("UP", arrowTowards(9f, -20f, 14f))
        assertEquals("DOWN", arrowTowards(-9f, 20f, 14f))
        assertEquals("LEFT", arrowTowards(-20f, 9f, 14f))
        assertEquals("RIGHT", arrowTowards(20f, -9f, 14f))
    }

    @Test
    fun aFingerThatRestsBetweenTwoArrowsKeepsTheOneItHas() {
        assertEquals("RIGHT", arrowTowards(20f, -21f, 14f, now = "RIGHT"))
        assertEquals("UP", arrowTowards(21f, -20f, 14f, now = "UP"))
        assertEquals("clearly up", "UP", arrowTowards(14f, -30f, 14f, now = "RIGHT"))
        assertEquals("the other way", "LEFT", arrowTowards(-20f, 0f, 14f, now = "RIGHT"))
    }

    @Test
    fun aFingerThatRestsAtTheEdgeKeepsItsArrow() {
        assertEquals("RIGHT", arrowTowards(13f, 0f, 14f, now = "RIGHT"))
        assertNull("well inside", arrowTowards(9f, 0f, 14f, now = "RIGHT"))
    }
}
