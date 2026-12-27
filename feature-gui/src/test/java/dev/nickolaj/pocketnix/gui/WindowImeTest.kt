package dev.nickolaj.pocketnix.gui

import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.SurfaceControl
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowImeTest {
    private val window = 7
    private val frames = ArrayList<ByteArray>()
    private var serial = 0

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
        override fun nextImeSerial() = ++serial
        override fun typedOn(deviceId: Int) {}
    }

    // The stub's methods do nothing; its constructor isn't public.
    private val imm = InputMethodManager::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
    private var windowFocused = true
    private val view = object : View(null) {
        override fun hasWindowFocus() = windowFocused
    }
    private val timer = ManualTimer()
    private var bound = true
    private val ime = WindowIme(view, window, session, WindowInput(window, session::send, { 1f }, Zoom(), session.modifiers), Zoom(), bound = { bound }, imm = imm, timer = timer)

    private fun field(session: Int, text: String = "", cursor: Int = 0, anchor: Int = cursor) = TextInputState(window, session, applied = serial, text, cursor, anchor, purpose = "normal", hints = emptySet(), cursorRect = null)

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
    fun aHardwareKeyThatAnInputMethodHandsBackIsNoVirtualKeyboards() {
        assertTrue(WindowIme.handedBack(deviceId = 7, scanCode = 30))
        assertTrue("a phone's built-in keyboard", WindowIme.handedBack(deviceId = 0, scanCode = 30))
        assertFalse(WindowIme.handedBack(KeyCharacterMap.VIRTUAL_KEYBOARD, scanCode = 0))
        assertFalse("Gboard's own", WindowIme.handedBack(KeyCharacterMap.VIRTUAL_KEYBOARD, scanCode = 30))
        assertFalse("nowhere on a keyboard", WindowIme.handedBack(deviceId = 0, scanCode = 0))
    }

    @Test
    fun aWordStillBeingComposedIsCommittedAsTheSurfaceGoes() {
        ime.textInput(field(session = 1))
        ime.connect(EditorInfo()).setComposingText("hello", 1)
        frames.clear()
        ime.release()
        assertEquals(listOf("hello"), frames.map { json(it).getString("commit") })
    }

    private fun commits() = frames.map { json(it) }.filter { it.has("commit") }.map { it.getInt("session") to it.getString("commit") }

    @Test
    fun aConnectionIsKeptUntilTheWindowHasTheFocusToMakeAnother() {
        ime.textInput(field(session = 1))
        val old = ime.connect(EditorInfo())
        windowFocused = false
        ime.windowFocus(false)
        ime.textInput(field(session = 2))
        assertTrue(old.commitText("a", 1))
        assertEquals(listOf(2 to "a"), commits())

        windowFocused = true
        ime.windowFocus(true)
        timer.advance(0)
        assertFalse(old.commitText("b", 1))
        assertEquals(listOf(2 to "a"), commits())
    }

    /** The key's release goes to the view that has the window by then, so a press here would stay down. */
    @Test
    fun aViewThatLostTheWindowTypesNothingMoreButTheWordItHad() {
        ime.textInput(field(session = 1))
        val c = ime.connect(EditorInfo())
        c.setComposingText("hel", 1)
        bound = false
        frames.clear()
        assertFalse(c.commitText("hello", 1))
        assertFalse(c.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_H)))
        assertFalse(ime.connect(EditorInfo()).commitText("x", 1))
        assertEquals(emptyList<ByteArray>(), frames)
        ime.release()
        assertEquals(listOf(1 to "hel"), commits())
    }

    @Test
    fun aWordComposedOnTheOldConnectionIsCommittedAsANewOneIsMade() {
        ime.textInput(field(session = 1))
        val old = ime.connect(EditorInfo())
        windowFocused = false
        ime.textInput(field(session = 2))
        old.setComposingText("hel", 1)
        windowFocused = true
        val new = ime.connect(EditorInfo())
        new.commitText("lo", 1)
        assertFalse(old.commitText("b", 1))
        assertEquals(listOf(2 to "hel", 2 to "lo"), commits().filter { it.second.isNotEmpty() })
    }

    /** What Firefox's address bar sends as it completes an address: it selects what it added, but GTK 3 tells only the cursor. */
    @Test
    fun anAddressCompletedAfterTheCursorKeepsTheConnection() {
        ime.textInput(field(session = 1))
        val c = ime.connect(EditorInfo())
        for ((i, letter) in "you".withIndex()) {
            assertTrue("$letter", c.commitText("$letter", 1))
            ime.textInput(field(session = 1, text = "youtube.com/", cursor = i + 1))
            timer.advance(1_000)
        }
        assertEquals(listOf(1 to "y", 1 to "o", 1 to "u"), commits())
        assertEquals("tube.com/", c.getTextAfterCursor(20, 0).toString())
    }

    @Test
    fun aBackspaceThatTookOnlyTheCompletionKeepsTheConnection() {
        ime.textInput(field(session = 1, text = "youtube.com/", cursor = 4))
        val c = ime.connect(EditorInfo())
        ime.virtualKey(KeyEvent.KEYCODE_DEL, char = 0, down = true, metaState = 0)
        ime.textInput(field(session = 1, text = "yout", cursor = 4))
        timer.advance(1_000)
        assertTrue(c.commitText("u", 1))
        assertEquals("youtu", c.getTextBeforeCursor(20, 0).toString())
    }

    /** GTK 4 and Qt drop the preedit of a field that's left, and Firefox loses what's typed next. */
    @Test
    fun aWordBeingComposedIsCommittedBeforeATouchLands() {
        ime.textInput(field(session = 1))
        val c = ime.connect(EditorInfo())
        c.setComposingText("hel", 1)
        ime.touched()
        assertEquals(listOf("", "hel"), commits().map { it.second })
        assertTrue("the same connection goes on", c.commitText("lo", 1))
    }

    @Test
    fun aWordBeingComposedIsCommittedBeforeTheGuestHearsThatTheFocusWent() {
        ime.textInput(field(session = 1))
        val c = ime.connect(EditorInfo())
        c.setComposingText("hel", 1)
        ime.pageFocus(false)
        assertEquals(listOf("", "hel"), commits().map { it.second })

        c.setComposingText("lo", 1)
        frames.clear()
        ime.windowFocus(false)
        assertEquals(listOf("lo"), commits().map { it.second })
        // The keyboard still composes it, for all it knows.
        ime.windowFocus(true)
        timer.advance(0)
        assertFalse(c.setComposingText("lop", 1))
    }

    @Test
    fun aClientThatChangedTheTextUnderTheCursorGetsANewConnection() {
        ime.textInput(field(session = 1))
        val c = ime.connect(EditorInfo())
        c.commitText("y", 1)
        ime.textInput(field(session = 1, text = "Y", cursor = 1))
        timer.advance(1_000)
        assertFalse(c.commitText("o", 1))
    }

    @Test
    fun aClientThatStillTellsOfTheTextBeforeAnEditIsAskedAndThenBelievedToHaveIt() {
        ime.textInput(field(session = 1))
        val c = ime.connect(EditorInfo())
        c.commitText("y", 1)
        ime.textInput(field(session = 1))
        frames.clear()
        timer.advance(1_000)
        assertEquals(listOf(1 to ""), commits())
        assertTrue(c.commitText("o", 1))
        assertEquals("yo", c.getTextBeforeCursor(9, 0).toString())
    }

    /** Firefox tells where a tap put its cursor only when something comes after it. */
    @Test
    fun aClientIsAskedWhereAClickPutItsCursor() {
        ime.textInput(field(session = 1, text = "hello", cursor = 5))
        val c = ime.connect(EditorInfo())
        ime.touched()
        ime.lifted()
        timer.advance(100)
        assertEquals(listOf(1 to ""), commits())
        ime.textInput(field(session = 1, text = "hello", cursor = 2))
        assertEquals("he", c.getTextBeforeCursor(9, 0).toString())
        timer.advance(1_000)
        assertEquals("asked once", 1, commits().size)
    }

    @Test
    fun aStateFromBeforeAnEditIsntTakenWhileTheClientAnswersIt() {
        ime.textInput(field(session = 1))
        val c = ime.connect(EditorInfo())
        c.commitText("y", 1)
        // The client is about to put its cursor back.
        ime.textInput(field(session = 1, text = "youtube.com/", cursor = 12))
        timer.advance(150)
        c.commitText("o", 1)
        timer.advance(150)
        ime.textInput(field(session = 1, text = "youtube.com/", cursor = 2))
        timer.advance(1_000)
        assertTrue(c.commitText("u", 1))
    }
}
