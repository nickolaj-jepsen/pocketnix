package dev.nickolaj.pocketnix.terminal

import android.view.KeyEvent
import dev.nickolaj.pocketnix.terminal.TerminalModel.Screen
import dev.nickolaj.pocketnix.terminal.ghostty.GhosttyEngine
import dev.nickolaj.pocketnix.terminal.ghostty.GhosttyGrid
import dev.nickolaj.pocketnix.terminal.ghostty.GhosttyModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

    // A command run at a prompt a shell marked with OSC 133, printing [lines] numbered lines.
    private fun marked(prompt: String, command: String, lines: Int) = "$ESC]133;A$BEL$prompt\$ $ESC]133;B$BEL$command\r\n$ESC]133;C$BEL" +
        (1..lines).joinToString("") { "$command $it\r\n" } + "$ESC]133;D;0$BEL"

    // The text of the viewport's first row.
    private fun topRow(): String {
        val frame = ByteBuffer.allocateDirect(1 shl 18).order(ByteOrder.LITTLE_ENDIAN)
        val grid = GhosttyGrid()
        var full = true
        do {
            frame.clear()
            frame.limit(model.render(frame, full))
            full = false
        } while (grid.apply(frame))
        return grid.lines[0].text().trimEnd()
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

    /** Neovim asks for its size in-band where it can, and then ignores the signal that has other programs draw anew. */
    @Test
    fun aFullScreenProgramThatGetsItsSizeInBandGetsItAgainAfterAReattach() {
        output("$ESC[?1049h$ESC[?2048h")
        backend.sink.onExit(null, "lost")
        model.drainOutput()
        val again = Backend()
        assertTrue(model.resume(again))
        again.awaitTyped("$ESC[48;6;40;120;400t")
        again.sink.onExit(0, null)
        model.drainOutput()
    }

    @Test
    fun aShellGetsNoSizeAfterAReattach() {
        output("$ESC[?1049h$ESC[?1049l")
        backend.sink.onExit(null, "lost")
        model.drainOutput()
        val again = Backend()
        assertTrue(model.resume(again))
        model.write("x")
        again.awaitTyped("x")
        again.sink.onExit(0, null)
        model.drainOutput()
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

    @Test
    fun aJumpLandsOnTheMarkedPromptsInTurn() {
        output(marked("one", "ls", 8) + marked("two", "df", 8) + marked("three", "du", 8))
        model.scrollToPrompt(-1)
        assertEquals("three$ du", topRow())
        model.scrollToPrompt(-1)
        assertEquals("two$ df", topRow())
        model.scrollToPrompt(1)
        assertEquals("three$ du", topRow())
    }

    @Test
    fun withoutMarksAJumpLeavesTheView() {
        output((1..20).joinToString("\r\n") { "line $it" })
        model.scroll(-5)
        assertEquals("line 10", topRow())
        model.scrollToPrompt(-1)
        assertEquals("line 10", topRow())
        model.scrollToPrompt(1)
        assertEquals("line 10", topRow())
    }

    private fun lines(range: IntRange) = output(range.joinToString("") { "line $it\r\n" })

    // The last line's end leaves the cursor on a row of its own.
    private fun assertFollows(last: Int) = assertEquals("line ${last - 4}", topRow())

    private fun countingChanges(): () -> Int {
        var changes = 0
        model.listener = object : TerminalModel.Listener {
            override fun screenChanged() {
                changes++
            }

            override fun titleChanged() = Unit
            override fun finished() = Unit
            override fun bell() = Unit
            override fun notify(title: String?, body: String) = Unit
            override fun copy(text: String) = Unit
            override fun colorsChanged() = Unit
        }
        return { changes }
    }

    @Test
    fun outputLeavesAViewInTheScrollbackOnItsTextAndMovesOneAtTheBottom() {
        lines(1..20)
        assertFollows(20)
        model.scroll(-6)
        assertEquals("line 10", topRow())
        for (n in 21..40) lines(n..n)
        output("$ESC[c")
        assertEquals("line 10", topRow())
        model.scroll(1000)
        lines(41..50)
        assertFollows(50)
    }

    @Test
    fun whatTheUserSendsShowsTheBottomAndHasItDrawn() {
        lines(1..20)
        val sends = mapOf<String, () -> Unit>(
            "text" to { model.write("x") },
            "a key" to { model.key(KeyEvent.KEYCODE_DPAD_UP) },
            "a paste" to { model.paste("x", submit = false) }
        )
        val changes = countingChanges()
        for ((what, send) in sends) {
            model.scroll(-6)
            val before = changes()
            send()
            assertFollows(20)
            assertEquals(what, before + 1, changes())
            send()
            assertEquals("$what at the bottom", before + 1, changes())
        }
    }

    @Test
    fun aSelectionKeepsTheViewFromWhatTheUserSends() {
        lines(1..20)
        model.scroll(-6)
        assertTrue(model.selectWord(0, 0))
        model.write("x")
        assertEquals("line 10", topRow())
        model.clearSelection()
        model.write("x")
        assertFollows(20)
    }

    @Test
    fun aViewWhoseTextIsTrimmedOffStaysAtTheOldestRow() {
        lines(1..90)
        model.scroll(-80)
        for (batch in (91..20_000).chunked(500)) lines(batch.first()..batch.last())
        val oldest = model.rows(Screen.ACTIVE).first().text.trimEnd()
        assertNotEquals("line 1", oldest)
        assertEquals(oldest, topRow())
        model.write("x")
        assertFollows(20_000)
    }

    @Test
    fun aClearedScrollbackOrAResetBringsTheViewToTheScreen() {
        for (clear in listOf("$ESC[H$ESC[2J$ESC[3J", "${ESC}c")) {
            lines(1..20)
            model.scroll(-6)
            output(clear)
            output("new")
            assertEquals("new", topRow())
            output("${ESC}c")
        }
    }

    @Test
    fun leavingTheAlternateScreenShowsTheBottom() {
        lines(1..20)
        model.scroll(-6)
        output("$ESC[?1049h")
        output("$ESC[Hfull screen")
        assertEquals("full screen", topRow())
        output("$ESC[?1049l")
        assertFollows(20)
    }

    @Test
    fun aMalformedOrEndlessMarkLeavesLaterMarksWorking() {
        output("$ESC]133$BEL$ESC]133;$BEL$ESC]133;Zz;k=?;=;;$BEL$ESC]133;D;nan$BEL$ESC]133;A;k=\u00ff\u0000$BEL")
        // Past the library's cap on one sequence, fed as a guest would send it.
        val chunk = "x".repeat(1 shl 16)
        output("$ESC]133;A;aid=")
        repeat(160) { output(chunk) }
        output(BEL)
        output(marked("one", "ls", 8) + marked("two", "df", 8))
        assertFalse("x".repeat(64) in model.transcript(Screen.MAIN))
        model.scrollToPrompt(-1)
        assertEquals("two$ df", topRow())
        model.scrollToPrompt(-1)
        assertEquals("one$ ls", topRow())
    }

    // Two bytes each, and each clears the screen and scrollback: the whole queue of them holds a desktop for seconds.
    @Test
    fun aFloodOfResetsLeavesTheMainThreadBetweenMessagesAndAtTheEnd() {
        val flood = "${ESC}c".repeat(8 * 1024).toByteArray()
        backend.sink.onOutput(flood, 0, flood.size)
        model.drainMessage()
        val taken = model.counters.bytesAppended
        assertTrue("took $taken of ${flood.size} bytes", taken in 1 until flood.size)
        backend.sink.onExit(0, null)
        model.drainMessage()
        assertTrue("the end waits for the output before it", model.running)
        model.drainOutput()
        assertFalse(model.running)
        assertEquals(flood.size.toLong(), model.counters.bytesAppended)
    }
}
