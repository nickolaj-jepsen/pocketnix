package dev.nickolaj.pocketnix.coreui

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PageKeysTest {
    private val modifiers = Modifiers()
    private val typed = ArrayList<String>()
    private val keys = PageKeys(modifiers, MutableStateFlow(null)) { typed += (if (modifiers.active(Modifier.SHIFT)) "Shift+" else "") + it }

    @Test
    fun aShiftedKeyHasShiftForItselfAlone() {
        keys.press("TAB", shifted = true)
        keys.press("TAB")
        assertEquals(listOf("Shift+TAB", "TAB"), typed)
    }

    @Test
    fun aShiftedKeyLeavesTheShiftUnderAnotherFinger() {
        modifiers.hold(Modifier.SHIFT, Modifiers.Holder.TOUCH)
        keys.press("TAB", shifted = true)
        assertTrue(modifiers.active(Modifier.SHIFT))
        modifiers.letGo(Modifier.SHIFT, Modifiers.Holder.TOUCH)
        assertFalse(modifiers.active(Modifier.SHIFT))
    }

    @Test
    fun aKeyThatFailsLeavesNoShiftBehind() {
        PageKeys(modifiers, MutableStateFlow(null)) { error("no terminal") }.press("TAB", shifted = true)
        assertFalse(modifiers.active(Modifier.SHIFT))
    }
}
