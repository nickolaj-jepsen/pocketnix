package dev.nickolaj.pocketnix.terminal

import android.view.KeyEvent
import dev.nickolaj.pocketnix.terminal.TerminalModel.Screen
import dev.nickolaj.pocketnix.terminal.ghostty.GhosttyEngine
import dev.nickolaj.pocketnix.terminal.ghostty.GhosttyModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

private const val ESC = "\u001b"
private const val BEL = "\u0007"

/** What the contract can't ask of every engine: Termux answers no OSC 4 query, and these go with libghostty-vt's defaults. */
class GhosttyModelTest {
    private class Backend : TerminalBackend {
        lateinit var sink: TerminalBackend.Sink
        private val typed = ByteArrayOutputStream()

        override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) {
            this.sink = sink
        }

        override fun write(data: ByteArray, offset: Int, count: Int) {
            synchronized(typed) { typed.write(data, offset, count) }
        }

        override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) = Unit

        override fun close() = Unit

        fun typedText() = synchronized(typed) { typed.toString(Charsets.UTF_8.name()) }

        fun awaitTyped(want: String) = await { typedText() == want }

        fun awaitEnd(end: String) = await { typedText().endsWith(end) }

        private fun await(done: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 5_000
            while (!done()) {
                check(System.currentTimeMillis() < deadline) { "typed ${typedText()}" }
                Thread.sleep(5)
            }
        }
    }

    private val backend = Backend()
    private lateinit var model: GhosttyModel

    @Before
    fun start() {
        assumeTrue("no native library", GhosttyEngine.available)
        model = GhosttyEngine.model(backend, 100, "test") as GhosttyModel
        model.resize(40, 6, 10, 20)
    }

    @After
    fun end() {
        if (::model.isInitialized) {
            backend.sink.onExit(0, null)
            model.drainOutput()
        }
    }

    private fun output(text: String) {
        val bytes = text.toByteArray()
        backend.sink.onOutput(bytes, 0, bytes.size)
        model.drainOutput()
    }

    private fun palette(vararg colors: Pair<String, String>) = GhosttyEngine.defaultPalette.with(colors.toMap())

    @Test
    fun anIndexedColourIsTheThemesUntilAProgramSetsOne() {
        model.setTheme(palette("color1" to "#102030"))
        output("$ESC]4;1;?$BEL")
        backend.awaitTyped("$ESC]4;1;rgb:1010/2020/3030$BEL")
    }

    @Test
    fun aThemeDropsAnIndexedColourTheProgramSet() {
        output("$ESC]4;1;#aabbcc$BEL")
        model.setTheme(palette("color1" to "#102030"))
        output("$ESC]4;1;?$BEL")
        backend.awaitTyped("$ESC]4;1;rgb:1010/2020/3030$BEL")
    }

    // A program's reset, and not only the model's, clears what it set.
    @Test
    fun aProgramsResetReturnsToTheTheme() {
        model.setTheme(palette("background" to "#1e1e2e"))
        output("$ESC]11;#102030$BEL")
        output("${ESC}c")
        output("$ESC]11;?$BEL")
        backend.awaitTyped("$ESC]11;rgb:1e1e/1e1e/2e2e$BEL")
    }

    // Nothing draws an image, so it would only hold memory the guest chooses; nor may one read the phone's own files.
    @Test
    fun aKittyImageIsRefusedHoweverItComes() {
        val file = File.createTempFile("image", ".rgb").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            deleteOnExit()
        }
        val path = Base64.getEncoder().encodeToString(file.path.toByteArray())
        output("${ESC}_Ga=t,f=24,s=1,v=1,i=6;AQID$ESC\\")
        output("${ESC}_Ga=t,t=f,f=24,s=1,v=1,i=7;$path$ESC\\")
        model.write("|end")
        backend.awaitEnd("|end")
        assertFalse(backend.typedText(), "OK" in backend.typedText())
    }

    @Test
    fun aDeviceAttributesQueryIsAnsweredWithoutSixel() {
        output("$ESC[c")
        backend.awaitTyped("$ESC[?62;22;52c")
    }

    @Test
    fun aSizeQueryIsAnsweredInCellsAndPixels() {
        output("$ESC[18t")
        backend.awaitTyped("$ESC[8;6;40t")
    }

    @Test
    fun aPlainSpaceIsNoKeyAndCtrlSpaceIsNul() {
        assertFalse(model.key(KeyEvent.KEYCODE_SPACE))
        assertTrue(model.key(KeyEvent.KEYCODE_SPACE, KeyEvent.META_CTRL_ON))
        backend.awaitTyped("\u0000")
    }

    @Test
    fun theKeysAProgramExpectsEncodeAsXterm() {
        val want = StringBuilder()
        for ((key, bytes) in listOf(
            KeyEvent.KEYCODE_ENTER to "\r",
            KeyEvent.KEYCODE_TAB to "\t",
            KeyEvent.KEYCODE_DEL to "\u007f",
            KeyEvent.KEYCODE_ESCAPE to ESC,
            KeyEvent.KEYCODE_BACK to ESC,
            KeyEvent.KEYCODE_F1 to "${ESC}OP",
            KeyEvent.KEYCODE_F12 to "$ESC[24~",
            KeyEvent.KEYCODE_PAGE_UP to "$ESC[5~",
            KeyEvent.KEYCODE_FORWARD_DEL to "$ESC[3~",
            KeyEvent.KEYCODE_MOVE_HOME to "$ESC[H"
        )) {
            assertTrue("$key", model.key(key))
            want.append(bytes)
            backend.awaitTyped(want.toString())
        }
    }

    @Test
    fun anEndInsideASequenceIsStillRead() {
        output("$ESC]2;half")
        backend.sink.onExit(null, "the reason given")
        model.drainOutput()
        assertTrue("the reason given" in model.transcript(Screen.ACTIVE))
    }
}
