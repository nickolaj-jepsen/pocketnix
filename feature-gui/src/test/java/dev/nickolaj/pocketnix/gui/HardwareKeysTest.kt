package dev.nickolaj.pocketnix.gui

import android.view.KeyEvent
import java.nio.ByteBuffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HardwareKeysTest {
    private val guest = GuestModifiers()
    private val frames = ArrayList<String>()
    private var clock = 0L
    private val pressed = HashMap<Key, Long>()

    /** One surface showing window [id], as docking and undocking make a new one. */
    private inner class Surface(private val id: Int = 7) {
        private val keys = HardwareKeys(id, guest)
        val input = WindowInput(id, { frames += decode(it) }, { 1f }, Zoom(), guest)

        /** A press [at] its time, which the key's release has too. */
        fun press(key: Key, meta: Int = 0, repeat: Boolean = false, at: Long = ++clock) {
            pressed[key] = at
            send(key, down = true, meta, repeat)
        }

        fun release(key: Key, meta: Int = 0, cancelled: Boolean = false) = send(key, down = false, meta, cancelled = cancelled)

        private fun send(key: Key, down: Boolean, meta: Int, repeat: Boolean = false, cancelled: Boolean = false) {
            for (f in checkNotNull(keys.key(key.code, key.scan, down, meta, pressed.getOrPut(key) { ++clock }, repeat, cancelled))) frames += decode(f)
        }

        private fun decode(f: ByteArray): String {
            val b = ByteBuffer.wrap(f)
            val type = b.get().toInt()
            b.getInt()
            if (type == GuiWire.JSON) return JSONObject(String(f, b.position(), b.remaining())).getString("type")
            assertEquals("every frame is for the window", id, b.getInt())
            return when (type) {
                GuiWire.KEY -> {
                    val scan = b.getInt()
                    "${Key.entries.first { it.scan == scan }} ${if (b.get().toInt() == 1) "down" else "up"}"
                }

                GuiWire.MODIFIERS -> "mods ${b.get()}"

                else -> "0x${type.toString(16)}"
            }
        }
    }

    private enum class Key(val code: Int, val scan: Int) {
        H(KeyEvent.KEYCODE_H, 35),
        KP7(KeyEvent.KEYCODE_NUMPAD_7, 71),
        CTRL(KeyEvent.KEYCODE_CTRL_LEFT, 29),
        SHIFT(KeyEvent.KEYCODE_SHIFT_LEFT, 42),
        ALT(KeyEvent.KEYCODE_ALT_LEFT, 56),
        ALT_GR(KeyEvent.KEYCODE_ALT_RIGHT, 100),
        CAPS(KeyEvent.KEYCODE_CAPS_LOCK, 58),
        NUM(KeyEvent.KEYCODE_NUM_LOCK, 69)
    }

    private fun sent(block: () -> Unit): List<String> {
        frames.clear()
        block()
        return frames.toList()
    }

    @Test
    fun aLetterAfterAltTabAwayAndBackHasNoAlt() {
        val s = Surface()
        s.input.focused()
        s.press(Key.ALT, ALT)
        // Android takes the Tab and cancels the Alt, whose release then has the press's meta state.
        s.release(Key.ALT, ALT, cancelled = true)
        val back = sent {
            s.input.focused()
            s.press(Key.H)
        }
        assertEquals(listOf("mods 0", "H down"), back)
    }

    @Test
    fun aCancelledReleaseSendsTheReleaseAlone() {
        val s = Surface()
        s.press(Key.CTRL, CTRL)
        assertEquals(listOf("CTRL up"), sent { s.release(Key.CTRL, CTRL, cancelled = true) })
        // A bridge's keyboard goes by MODIFIERS alone, so what's typed next tells it that Ctrl is up.
        assertEquals(listOf("mods 0", "text"), sent { s.input.type("h") })
    }

    @Test
    fun shiftPressedElsewhereAppliesToTheFirstLetter() {
        val s = Surface()
        s.input.focused()
        assertEquals(listOf("mods $MOD_SHIFT", "H down"), sent { s.press(Key.H, SHIFT) })
    }

    @Test
    fun pressesSayTheirModifiersOnceAndRepeatsAreNotSent() {
        val s = Surface()
        assertEquals(listOf("mods $MOD_CAPS", "H down"), sent { s.press(Key.H, CAPS) })
        assertEquals(emptyList<String>(), sent { s.press(Key.H, CAPS, repeat = true) })
        assertEquals(listOf("H up"), sent { s.release(Key.H, CAPS) })
        assertEquals("the guest's Ctrl may be on Caps Lock's key", listOf("H down"), sent { s.press(Key.H, CAPS) })
    }

    @Test
    fun aLetterWhileCapsLockIsDownLeavesWhatTheGuestHasOnItHeld() {
        val s = Surface()
        s.input.focused()
        s.press(Key.CAPS)
        val letter = sent {
            s.press(Key.H)
            s.release(Key.H)
        }
        assertEquals(listOf("H down", "H up"), letter)
    }

    @Test
    fun theFirstPressAfterAReconnectSaysItsModifiers() {
        val s = Surface()
        s.press(Key.H, CAPS)
        guest.unsure()
        assertEquals(listOf("mods $MOD_CAPS", "H down"), sent { s.press(Key.H, CAPS) })
    }

    @Test
    fun aModifiersOwnKeyGoesBeforeWhatItChanges() {
        val s = Surface()
        assertEquals(listOf("SHIFT down", "mods $MOD_SHIFT"), sent { s.press(Key.SHIFT, SHIFT) })
        assertEquals(listOf("SHIFT up", "mods 0"), sent { s.release(Key.SHIFT) })
    }

    @Test
    fun aLockIsToldOfAtItsRelease() {
        val s = Surface()
        assertEquals("the guest turned it on at the press", listOf("CAPS down"), sent { s.press(Key.CAPS) })
        assertEquals(listOf("CAPS up", "mods $MOD_CAPS"), sent { s.release(Key.CAPS, CAPS) })
    }

    @Test
    fun turningOffALockTheGuestNeverHeardOfDoesNotLeaveItOnThere() {
        val s = Surface()
        s.input.focused()
        s.press(Key.CAPS, CAPS)
        assertEquals("the press turned the guest's on", listOf("CAPS up", "mods 0"), sent { s.release(Key.CAPS) })
    }

    @Test
    fun numLockHoldsForTheFirstKeypadKeyOnANewSurface() {
        Surface().run {
            press(Key.NUM)
            release(Key.NUM, NUM)
        }
        val docked = Surface()
        assertEquals(listOf("mods $MOD_NUM"), sent { docked.input.focused() })
        assertEquals(listOf("KP7 down"), sent { docked.press(Key.KP7, NUM) })
    }

    @Test
    fun capsStaysOverADockAndAHeldModifierDoesNot() {
        Surface().run {
            press(Key.H, CAPS or CTRL)
            release(Key.H, CAPS or CTRL)
        }
        assertEquals(listOf("mods $MOD_CAPS"), sent { Surface().input.focused() })
    }

    @Test
    fun theRowsModifiersAddToTheKeyboards() {
        val s = Surface()
        s.press(Key.SHIFT, SHIFT)
        assertEquals(listOf("mods ${MOD_CTRL or MOD_SHIFT}", "H down", "H up", "mods $MOD_SHIFT"), sent { s.input.tap(Key.H.scan, extra = GuiWire.MOD_CTRL) })
    }

    @Test
    fun aPressHandedBackAfterItsReleaseIsATap() {
        val s = Surface()
        s.release(Key.H)
        assertEquals(listOf("H down", "H up"), sent { s.press(Key.H, at = pressed.getValue(Key.H)) })
        assertEquals("the next is held", listOf("H down"), sent { s.press(Key.H) })
    }

    @Test
    fun aPressHandedBackLateHasItsOwnModifiersAndLeavesThoseHeldNow() {
        val s = Surface()
        s.release(Key.H)
        val at = pressed.getValue(Key.H)
        s.press(Key.CTRL, CTRL)
        assertEquals(listOf("mods 0", "H down", "H up", "mods $MOD_CTRL"), sent { s.press(Key.H, at = at) })
    }

    @Test
    fun aShiftHandedBackLateDoesNotStayDown() {
        val s = Surface()
        s.release(Key.SHIFT)
        assertEquals(listOf("SHIFT down", "mods $MOD_SHIFT", "SHIFT up", "mods 0"), sent { s.press(Key.SHIFT, SHIFT, at = pressed.getValue(Key.SHIFT)) })
    }

    @Test
    fun aLockHandedBackLateIsAsAndroidHasIt() {
        val s = Surface()
        s.release(Key.CAPS, CAPS)
        assertEquals("the press turns the guest's off again", listOf("CAPS down", "CAPS up", "mods $MOD_CAPS"), sent { s.press(Key.CAPS, at = pressed.getValue(Key.CAPS)) })
    }

    @Test
    fun aCharacterUnderAHeldAltGrIsOneMoreKey() {
        val s = Surface()
        assertEquals(listOf("ALT_GR down", "mods $MOD_ALT"), sent { s.press(Key.ALT_GR, ALT_GR) })
        assertEquals(listOf("H down"), sent { s.press(Key.H, ALT_GR) })
    }

    @Test
    fun aCharacterHandedBackAfterAltGrWentUpHasItAgain() {
        val s = Surface()
        s.press(Key.ALT_GR, ALT_GR)
        s.release(Key.ALT_GR)
        assertEquals(listOf("ALT_GR down", "H down", "ALT_GR up"), sent { s.press(Key.H, ALT_GR) })
        assertEquals("no Alt stays", listOf("H up"), sent { s.release(Key.H, ALT_GR) })
    }

    /** The side that lost the focus had AltGr's release cancelled, and the other hears only its repeats. */
    @Test
    fun aCharacterUnderAnAltGrHeldWhileTheFocusMovesHasAltGrAndNoAlt() {
        val s = Surface()
        s.press(Key.ALT_GR, ALT_GR)
        val moved = sent {
            s.release(Key.ALT_GR, ALT_GR, cancelled = true)
            s.press(Key.ALT_GR, ALT_GR, repeat = true)
            s.press(Key.H, ALT_GR)
            s.release(Key.H, ALT_GR)
        }
        assertEquals(listOf("ALT_GR up", "mods 0", "ALT_GR down", "H down", "ALT_GR up", "H up"), moved)
    }

    @Test
    fun aKeyTheGuestHasNoCodeForIsLeftToAndroid() {
        assertNull(HardwareKeys(7, guest).key(KeyEvent.KEYCODE_UNKNOWN, 0, down = true, metaState = 0, downTime = 1))
    }

    private companion object {
        const val SHIFT = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        const val CTRL = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        const val ALT = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        const val ALT_GR = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
        const val CAPS = KeyEvent.META_CAPS_LOCK_ON
        const val NUM = KeyEvent.META_NUM_LOCK_ON

        const val MOD_SHIFT = GuiWire.MOD_SHIFT
        const val MOD_CTRL = GuiWire.MOD_CTRL
        const val MOD_ALT = GuiWire.MOD_ALT
        const val MOD_CAPS = GuiWire.MOD_CAPS
        const val MOD_NUM = GuiWire.MOD_NUM
    }
}
