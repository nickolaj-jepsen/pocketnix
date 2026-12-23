package dev.nickolaj.pocketnix.terminal

import android.view.KeyEvent
import dev.nickolaj.pocketnix.terminal.termux.TermuxEngine
import dev.nickolaj.pocketnix.terminal.termux.TermuxModel
import java.lang.ref.WeakReference
import org.junit.Assert.assertEquals
import org.junit.Test

/** What only this engine's internals show: Termux answers no query for an indexed colour, so the contract can't see them. */
class TermuxModelTest {
    private object Idle : TerminalBackend {
        lateinit var sink: TerminalBackend.Sink

        override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) {
            this.sink = sink
        }

        override fun write(data: ByteArray, offset: Int, count: Int) {}
        override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {}
        override fun close() {}
    }

    @Test
    fun theViewShowingItFollowsTheCursorsState() {
        val model = TermuxEngine.model(Idle, 100, "test") as TermuxModel
        model.resize(80, 24, 10, 20)
        val states = mutableListOf<Boolean>()
        val blink: (Boolean) -> Unit = { states += it }
        model.cursorBlink = WeakReference(blink)
        val hide = "\u001b[?25l".toByteArray()
        Idle.sink.onOutput(hide, 0, hide.size)
        model.drainOutput()
        assertEquals(listOf(false), states)
    }

    @Test
    fun theViewShowingItHearsOfWhatIsTypedPastTheView() {
        val model = TermuxEngine.model(Idle, 100, "test") as TermuxModel
        model.resize(80, 24, 10, 20)
        var typed = 0
        val hear: () -> Unit = { typed++ }
        model.typed = WeakReference(hear)
        model.write("a")
        assertEquals("text", 1, typed)
        model.key(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals("a key", 2, typed)
        model.paste("pasted", submit = false)
        assertEquals("a paste", 3, typed)
        model.paste("", submit = false)
        assertEquals("nothing pasted", 3, typed)
    }

    @Test
    fun theThemesIndexedColoursReachTheEmulator() {
        val model = TermuxEngine.model(Idle, 100, "test") as TermuxModel
        model.resize(80, 24, 10, 20)
        model.setTheme(TermuxEngine.defaultPalette.with(mapOf("color3" to "#a6adc8")))
        assertEquals(0xffa6adc8.toInt(), model.session.emulator.mColors.mCurrentColors[3])
    }
}
