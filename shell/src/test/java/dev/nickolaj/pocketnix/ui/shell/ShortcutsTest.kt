package dev.nickolaj.pocketnix.ui.shell

import android.view.KeyEvent
import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Window `front` is on the strip's page in front, and `docked` outside it. */
class ShortcutsTest {
    private val front = WindowKey("local", WindowKind.WINDOW, "front")
    private val docked = WindowKey("local", WindowKind.WINDOW, "docked")
    private val strip = Strip("local", listOf(Column(ColumnId(1), listOf(Place(WindowKind.WINDOW, "front", front)))), Focus.On(ColumnId(1)))
    private var overview = false

    /** What came of the keys, in order. */
    private val came = ArrayList<Any>()
    private val shortcuts = Shortcuts(
        { strip },
        { overview },
        { listOf(front, docked).associateWith { WindowEntry(it, it.id, "", it.id, Origin.User, page = object : FeatureContent {}, setOnMonitor = {}) } },
        { came += "refocus" },
        { came += it }
    )

    private fun key(code: Int, down: Boolean, meta: Int, window: WindowKey?, scanCode: Int = 0, repeat: Boolean = false) = shortcuts.key(if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, code, scanCode, repeat, meta, window) { came += it }

    private fun holdCtrlAlt(window: WindowKey?) {
        assertFalse(key(KeyEvent.KEYCODE_CTRL_LEFT, true, CTRL, window, scanCode = 58))
        assertFalse(key(KeyEvent.KEYCODE_ALT_LEFT, true, CTRL_ALT, window, scanCode = 56))
        came.clear()
    }

    @Test
    fun aShortcutIsForThePageInFrontOnceItsModifiersAreLetGoOf() {
        holdCtrlAlt(null)
        assertTrue(key(KeyEvent.KEYCODE_M, true, CTRL_ALT, null))
        assertEquals(listOf(KeyUp(KeyEvent.KEYCODE_CTRL_LEFT, 58, ALT), KeyUp(KeyEvent.KEYCODE_ALT_LEFT, 56, 0), ShellMove.Monitor(front, true)), came)
    }

    @Test
    fun aShortcutIsForTheWindowThatHasTheKeys() {
        holdCtrlAlt(docked)
        assertTrue(key(KeyEvent.KEYCODE_M, true, CTRL_ALT, docked))
        assertEquals(listOf(KeyUp(KeyEvent.KEYCODE_CTRL_LEFT, 58, ALT), KeyUp(KeyEvent.KEYCODE_ALT_LEFT, 56, 0), ShellMove.Monitor(docked, true)), came)
    }

    @Test
    fun otherKeysAreThePagesWhichIsToHaveTheFocus() {
        assertFalse(key(KeyEvent.KEYCODE_C, true, CTRL, null))
        assertEquals(listOf<Any>("refocus"), came)
    }

    @Test
    fun otherKeysOfAnotherWindowLeaveTheFocusAlone() {
        assertFalse(key(KeyEvent.KEYCODE_C, true, CTRL, docked))
        assertEquals(emptyList<Any>(), came)
    }

    @Test
    fun aShortcutsReleaseReachesNobody() {
        holdCtrlAlt(null)
        key(KeyEvent.KEYCODE_M, true, CTRL_ALT, null)
        came.clear()
        assertTrue(key(KeyEvent.KEYCODE_M, true, CTRL_ALT, null, repeat = true))
        assertTrue(key(KeyEvent.KEYCODE_M, false, 0, null))
        assertEquals(emptyList<Any>(), came)
    }

    @Test
    fun aShortcutGoesByWhatShowsNow() {
        overview = true
        assertTrue("nothing is in front", key(KeyEvent.KEYCODE_M, true, CTRL_ALT, null))
        assertEquals(emptyList<Any>(), came)
        key(KeyEvent.KEYCODE_DPAD_DOWN, true, CTRL_ALT, null)
        assertEquals(listOf<Any>(ShellMove.Overview(false)), came)
    }

    private companion object {
        const val CTRL = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        const val ALT = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        const val CTRL_ALT = CTRL or ALT
    }
}
