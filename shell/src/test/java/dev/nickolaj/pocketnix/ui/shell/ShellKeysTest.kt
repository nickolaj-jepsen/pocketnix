package dev.nickolaj.pocketnix.ui.shell

import android.view.KeyEvent
import dev.nickolaj.pocketnix.ui.shell.Modifier.ALT
import dev.nickolaj.pocketnix.ui.shell.Modifier.CTRL
import dev.nickolaj.pocketnix.ui.shell.Modifier.META
import dev.nickolaj.pocketnix.ui.shell.Modifier.SHIFT
import org.junit.Assert.assertEquals
import org.junit.Test

class ShellKeysTest {
    private val ctrlAlt = setOf(CTRL, ALT)
    private val keys = ShellKeys(ctrlAlt)

    private fun down(code: Int, pressed: Set<Modifier> = ctrlAlt, repeat: Boolean = false, on: ShellKeys = keys) = on.key(code, down = true, repeat = repeat, pressed = pressed)
    private fun up(code: Int, pressed: Set<Modifier> = ctrlAlt) = keys.key(code, down = false, repeat = false, pressed = pressed)

    @Test
    fun everyKeyHasItsAction() {
        val want = mapOf(
            KeyEvent.KEYCODE_DPAD_LEFT to ShellAction.PREVIOUS,
            KeyEvent.KEYCODE_DPAD_RIGHT to ShellAction.NEXT,
            KeyEvent.KEYCODE_DPAD_UP to ShellAction.OVERVIEW,
            KeyEvent.KEYCODE_DPAD_DOWN to ShellAction.DOWN,
            KeyEvent.KEYCODE_MOVE_HOME to ShellAction.FIRST,
            KeyEvent.KEYCODE_MOVE_END to ShellAction.LAUNCHER,
            KeyEvent.KEYCODE_ENTER to ShellAction.NEW_TERMINAL,
            KeyEvent.KEYCODE_NUMPAD_ENTER to ShellAction.NEW_TERMINAL,
            KeyEvent.KEYCODE_W to ShellAction.CLOSE,
            KeyEvent.KEYCODE_F to ShellAction.FULLSCREEN,
            KeyEvent.KEYCODE_M to ShellAction.MONITOR
        )
        for ((code, action) in want) assertEquals(KeyEvent.keyCodeToString(code) ?: "$code", KeyResult.Act(action, setOf(CTRL, ALT)), down(code))
    }

    @Test
    fun otherKeysAreThePages() {
        assertEquals(KeyResult.Pass, down(KeyEvent.KEYCODE_C))
        assertEquals(KeyResult.Pass, up(KeyEvent.KEYCODE_C))
    }

    @Test
    fun onlyTheExactModifiersCount() {
        for (pressed in listOf(emptySet(), setOf(CTRL), setOf(CTRL, ALT, SHIFT), setOf(CTRL, ALT, META))) {
            assertEquals("$pressed", KeyResult.Pass, down(KeyEvent.KEYCODE_W, pressed))
        }
    }

    @Test
    fun theModifiersCanBeOthers() {
        val meta = ShellKeys(setOf(META))
        assertEquals(KeyResult.Act(ShellAction.CLOSE, setOf(META)), down(KeyEvent.KEYCODE_W, setOf(META), on = meta))
        assertEquals(KeyResult.Pass, down(KeyEvent.KEYCODE_W, ctrlAlt, on = meta))
    }

    @Test
    fun withoutModifiersNoKeyIsTheShells() {
        assertEquals(KeyResult.Pass, down(KeyEvent.KEYCODE_W, emptySet(), on = ShellKeys(emptySet())))
    }

    @Test
    fun theReleaseOfAShellKeyIsSwallowedOnceEvenAfterItsModifiers() {
        down(KeyEvent.KEYCODE_W)
        assertEquals(KeyResult.Swallow, up(KeyEvent.KEYCODE_W, emptySet()))
        assertEquals(KeyResult.Pass, up(KeyEvent.KEYCODE_W, emptySet()))
    }

    @Test
    fun aKeyPressedBeforeTheModifiersStaysThePages() {
        down(KeyEvent.KEYCODE_W, emptySet())
        assertEquals(KeyResult.Pass, down(KeyEvent.KEYCODE_W, ctrlAlt, repeat = true))
        assertEquals(KeyResult.Pass, up(KeyEvent.KEYCODE_W))
    }

    @Test
    fun aKeyWhoseReleaseWasLostIsThePagesAgain() {
        down(KeyEvent.KEYCODE_W)
        assertEquals(KeyResult.Pass, down(KeyEvent.KEYCODE_W, emptySet()))
        assertEquals(KeyResult.Pass, up(KeyEvent.KEYCODE_W, emptySet()))
    }

    @Test
    fun aHeldKeyKeepsMovingButClosesOnce() {
        down(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(KeyResult.Act(ShellAction.NEXT, setOf(CTRL, ALT)), down(KeyEvent.KEYCODE_DPAD_RIGHT, repeat = true))
        assertEquals(KeyResult.Swallow, down(KeyEvent.KEYCODE_DPAD_RIGHT, emptySet(), repeat = true))
        down(KeyEvent.KEYCODE_W)
        assertEquals(KeyResult.Swallow, down(KeyEvent.KEYCODE_W, repeat = true))
    }
}
