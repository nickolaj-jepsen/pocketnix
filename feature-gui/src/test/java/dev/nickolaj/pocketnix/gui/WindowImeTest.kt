package dev.nickolaj.pocketnix.gui

import android.view.KeyEvent
import android.view.SurfaceControl
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class WindowImeTest {
    private val window = 7
    private val frames = ArrayList<ByteArray>()

    private val session = object : WindowSession {
        override val currentTextInput = TextInputState.NONE
        override val drawsCursor = false
        override val modifiers = GuestModifiers()
        override fun send(frame: ByteArray) {
            frames += frame
        }

        override fun inputMode(id: Int) = InputMode.TOUCH
        override fun presetScale(id: Int, density: Float) = 1f
        override fun fitScale(id: Int, width: Int, height: Int, density: Float) = 1f
        override fun contentSize(id: Int) = 0 to 0
        override fun attach(h: WindowHost, parent: SurfaceControl, width: Int, height: Int) {}
        override fun detach(h: WindowHost) {}
        override fun windowState(h: WindowHost, s: WindowState) {}
        override fun nextImeSerial() = 1
        override fun typedOn(deviceId: Int) {}
    }

    // The stub's methods do nothing; its constructor isn't public.
    private val imm = InputMethodManager::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    private val ime = WindowIme(View(null), window, session, WindowInput(window, session::send, { 1f }, Zoom(), session.modifiers), Zoom(), imm = imm)

    private fun json(f: ByteArray) = JSONObject(String(f, 5, f.size - 5))

    @Test
    fun aVirtualKeyboardsCtrlIsNoTapOfItsOwn() {
        ime.virtualKey(KeyEvent.KEYCODE_CTRL_LEFT, char = 0, down = true, KeyEvent.META_CTRL_ON)
        assertEquals(emptyList<Int>(), frames.map { it[0].toInt() })
        ime.virtualKey(KeyEvent.KEYCODE_C, char = 'c'.code, down = true, KeyEvent.META_CTRL_ON)
        assertEquals(listOf(GuiWire.MODIFIERS, GuiWire.JSON, GuiWire.MODIFIERS), frames.map { it[0].toInt() })
        assertEquals("c", json(frames[1]).getString("text"))
    }

    @Test
    fun aWordStillBeingComposedIsCommittedAsTheSurfaceGoes() {
        ime.textInput(TextInputState(window, session = 1, applied = 0, text = "", cursor = 0, anchor = 0, purpose = "normal", hints = emptySet(), cursorRect = null))
        ime.connect(EditorInfo()).setComposingText("hello", 1)
        frames.clear()
        ime.release()
        assertEquals(listOf("hello"), frames.map { json(it).getString("commit") })
    }
}
