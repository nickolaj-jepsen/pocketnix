package dev.nickolaj.pocketnix.terminal

import android.view.KeyEvent
import dev.nickolaj.pocketnix.terminal.TerminalModel.Screen
import dev.nickolaj.pocketnix.terminal.termux.TermuxEngine
import dev.nickolaj.pocketnix.terminal.termux.TermuxModel
import java.io.ByteArrayOutputStream
import java.util.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

private const val ESC = "\u001b"
private const val BEL = "\u0007"

/** What any [TerminalModel] promises, on the JVM; this test's thread stands in for the main thread. */
@RunWith(Parameterized::class)
class TerminalModelContractTest(private val fixture: Fixture) {
    /** An [engine], and how to run on this thread what the real main thread would. */
    class Fixture(val engine: TerminalEngine, val pump: (TerminalModel) -> Unit) {
        override fun toString() = engine.id
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun engines() = listOf(Fixture(TermuxEngine) { (it as TermuxModel).drainOutput() })
    }

    private class Backend : TerminalBackend {
        lateinit var sink: TerminalBackend.Sink
        var started: List<Int>? = null
        val resizes = mutableListOf<List<Int>>()
        var closes = 0
        var disconnects = 0
        private val typed = ByteArrayOutputStream()

        override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) {
            started = listOf(columns, rows, cellWidthPixels, cellHeightPixels)
            this.sink = sink
        }

        override fun write(data: ByteArray, offset: Int, count: Int) {
            synchronized(typed) { typed.write(data, offset, count) }
        }

        override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
            resizes += listOf(columns, rows, cellWidthPixels, cellHeightPixels)
        }

        override fun close() {
            closes++
        }

        override fun disconnect() {
            disconnects++
        }

        fun typed() = synchronized(typed) { typed.toString(Charsets.UTF_8.name()) }

        /** Waits until the model's writer thread has handed over [want] exactly. */
        fun awaitTyped(want: String) {
            val deadline = System.currentTimeMillis() + 5_000
            while (typed() != want) {
                check(System.currentTimeMillis() < deadline) { "typed ${typed()}, not $want" }
                Thread.sleep(5)
            }
        }
    }

    private class Events : TerminalModel.Listener {
        var screenChanges = 0
        var titles = 0
        var finished = 0
        var bells = 0
        var colorChanges = 0
        val notifications = mutableListOf<Pair<String?, String>>()
        val copies = mutableListOf<String>()

        override fun screenChanged() {
            screenChanges++
        }

        override fun titleChanged() {
            titles++
        }

        override fun finished() {
            finished++
        }

        override fun bell() {
            bells++
        }

        override fun notify(title: String?, body: String) {
            notifications += title to body
        }

        override fun copy(text: String) {
            copies += text
        }

        override fun pasteRequested() {}

        override fun colorsChanged() {
            colorChanges++
        }

        override fun cursorBlink(enabled: Boolean) {}
    }

    private inner class Rig(columns: Int = 40, rows: Int = 6, version: String = "test-version") {
        val backend = Backend()
        val events = Events()
        val model = fixture.engine.model(backend, 100, version).also {
            it.listener = events
            it.resize(columns, rows, 10, 20)
        }

        /** The backend delivers [output]; the main thread takes it in. */
        fun output(output: String) {
            val bytes = output.toByteArray()
            backend.sink.onOutput(bytes, 0, bytes.size)
            fixture.pump(model)
        }

        /** The session ends as the backend reports it. */
        fun exit(status: Int?, reason: String? = null) {
            backend.sink.onExit(status, reason)
            fixture.pump(model)
        }
    }

    private val rigs = mutableListOf<Rig>()

    private fun rig(columns: Int = 40, rows: Int = 6, version: String = "test-version") = Rig(columns, rows, version).also { rigs += it }

    @After
    fun endSessions() = rigs.forEach { if (it.model.running) it.exit(0) }

    @Test
    fun theFirstResizeStartsTheBackendAtThatSize() {
        val backend = Backend()
        val model = fixture.engine.model(backend, 100, "test-version")
        assertEquals(null, backend.started)
        model.resize(80, 24, 10, 20)
        assertEquals(listOf(80, 24, 10, 20), backend.started)
        assertEquals("the start isn't also a resize", emptyList<List<Int>>(), backend.resizes)
        backend.sink.onExit(0, null)
        fixture.pump(model)
    }

    @Test
    fun beforeTheFirstResizeReadsAreEmptyAndNothingIsTaken() {
        val backend = Backend()
        val model = fixture.engine.model(backend, 100, "test-version")
        assertEquals("", model.transcript(Screen.ACTIVE))
        assertEquals(emptyList<BufferRow>(), model.rows(Screen.MAIN))
        assertEquals(emptyList<LinkAt>(), model.hyperlinks(Screen.MAIN))
        assertFalse(model.mouseTracking)
        assertFalse(model.alternateScreen)
        assertFalse(model.paste("x", submit = false))
        assertFalse(model.key(KeyEvent.KEYCODE_DPAD_UP))
        model.reset()
    }

    @Test
    fun laterResizesTellTheBackendTheCellPixels() {
        val r = rig(columns = 40, rows = 6)
        r.model.resize(100, 30, 12, 24)
        assertEquals(listOf(listOf(100, 30, 12, 24)), r.backend.resizes)
    }

    @Test
    fun aResizeReflowsTheTranscript() {
        val r = rig(columns = 40, rows = 6)
        r.output("abcdefghijklmnopqrst")
        r.model.resize(10, 6, 10, 20)
        assertEquals("abcdefghijklmnopqrst", r.model.transcript(Screen.ACTIVE))
    }

    @Test
    fun outputReachesTheTranscriptAndTheListener() {
        val r = rig()
        r.output("hello\r\n\r\n")
        assertEquals("trimmed", "hello", r.model.transcript(Screen.ACTIVE))
        assertTrue(r.events.screenChanges > 0)
    }

    @Test
    fun anEmptyDeliveryIsNothing() {
        val r = rig()
        assertTrue(r.backend.sink.onOutput(ByteArray(0), 0, 0))
        fixture.pump(r.model)
        assertTrue(r.model.running)
    }

    @Test
    fun wrappedLinesJoinInTheTranscriptAndWrapInTheRows() {
        val r = rig(columns = 10)
        r.output("abcdefghijklmnopqrst\r\nnext")
        assertEquals("abcdefghijklmnopqrst\nnext", r.model.transcript(Screen.ACTIVE))
        val rows = r.model.rows(Screen.ACTIVE)
        assertEquals("abcdefghij", rows[0].text)
        assertTrue(rows[0].wraps)
        assertEquals("klmnopqrst", rows[1].text)
        assertFalse(rows[1].wraps)
    }

    @Test
    fun aHalfWrittenEscapeSequenceDoesntStopTheReads() {
        val r = rig()
        r.output("before\r\n$ESC[3")
        assertEquals("before", r.model.transcript(Screen.MAIN))
        r.output("1mafter")
        assertEquals("before\nafter", r.model.transcript(Screen.ACTIVE))
    }

    @Test
    fun scrollbackIsReadableFromItsOldestRow() {
        val r = rig(rows = 6)
        r.output((1..20).joinToString("\r\n") { "line$it" })
        val scrollback = r.model.scrollbackRows(Screen.ACTIVE)
        assertEquals(14, scrollback)
        val rows = r.model.rows(Screen.ACTIVE)
        assertEquals(20, rows.size)
        assertEquals("line1", rows.first().text.trimEnd())
        assertEquals("line20", rows.last().text.trimEnd())
        assertTrue(r.model.transcript(Screen.ACTIVE).startsWith("line1\n"))
    }

    @Test
    fun theActiveScreenIsTheAlternateOneWhileTheMainKeepsTheShell() {
        val r = rig(rows = 6)
        val shell = (1..20).joinToString("\r\n") { "shell$it" }
        r.output("$shell\r\n")
        assertFalse(r.model.alternateScreen)
        assertEquals(r.model.transcript(Screen.MAIN), r.model.transcript(Screen.ACTIVE))

        r.output("$ESC[?1049htui-text")
        assertTrue(r.model.alternateScreen)
        assertEquals("tui-text", r.model.transcript(Screen.ACTIVE))
        assertEquals(0, r.model.scrollbackRows(Screen.ACTIVE))
        val main = r.model.transcript(Screen.MAIN)
        assertTrue(main, main.startsWith("shell1\n"))
        assertTrue(main, main.endsWith("shell20"))
        assertFalse(main, "tui-text" in main)

        r.output("$ESC[?1049l")
        assertFalse(r.model.alternateScreen)
        assertFalse("tui-text" in r.model.transcript(Screen.ACTIVE))
    }

    @Test
    fun readingMainWhileTheAlternateShowsLeavesTheModelAlone() {
        val r = rig()
        r.output("shell\r\n$ESC[?1049htui")
        r.model.transcript(Screen.MAIN)
        r.model.rows(Screen.MAIN)
        assertTrue(r.model.alternateScreen)
        r.output("-more")
        assertEquals("tui-more", r.model.transcript(Screen.ACTIVE))
    }

    @Test
    fun oscEightLinksComeWithTheirCells() {
        val r = rig()
        r.output("ab$ESC]8;;https://example.org/x$BEL" + "link$ESC]8;;$BEL\r\nplain")
        assertEquals(listOf(LinkAt("https://example.org/x", 0, 2)), r.model.hyperlinks(Screen.ACTIVE))
    }

    @Test
    fun aLinkInTheShellIsntOnTheAlternateScreen() {
        val r = rig()
        r.output("$ESC]8;;https://example.org/x$BEL" + "link$ESC]8;;$BEL\r\n$ESC[?1049h")
        assertEquals(emptyList<LinkAt>(), r.model.hyperlinks(Screen.ACTIVE))
        assertEquals(listOf("https://example.org/x"), r.model.hyperlinks(Screen.MAIN).map { it.url })
    }

    @Test
    fun aWrappedPlainUrlIsFoundAcrossItsRows() {
        val r = rig(columns = 20)
        r.output("see https://example.org/a/long/path now")
        val links = plainLinks(r.model.rows(Screen.ACTIVE), -r.model.scrollbackRows(Screen.ACTIVE))
        assertEquals(listOf(LinkAt("https://example.org/a/long/path", 0, 4)), links)
    }

    @Test
    fun theProgramSetsTheTitle() {
        val r = rig()
        assertEquals(null, r.model.title)
        r.output("$ESC]2;my title$BEL")
        assertEquals("my title", r.model.title)
        assertEquals(1, r.events.titles)
    }

    @Test
    fun aBellAndNotificationsReachTheListener() {
        val r = rig()
        r.output(BEL)
        assertEquals(1, r.events.bells)
        r.output("$ESC]9;done$BEL")
        r.output("$ESC]777;notify;Build;finished$BEL")
        assertEquals(listOf(null to "done", "Build" to "finished"), r.events.notifications)
    }

    @Test
    fun oscFiftyTwoCopies() {
        val r = rig()
        r.output("$ESC]52;c;aGVsbG8gY2xpcGJvYXJk$BEL")
        assertEquals(listOf("hello clipboard"), r.events.copies)
    }

    // A guest asking to read the clipboard gets nothing, and mustn't wipe it either.
    @Test
    fun aClipboardQueryIsNeitherACopyNorAPaste() {
        val r = rig()
        r.output("$ESC]52;c;?$BEL")
        assertEquals(emptyList<String>(), r.events.copies)
        r.model.write("next")
        r.backend.awaitTyped("next")
    }

    @Test
    fun writesReachTheBackendInOrder() {
        val r = rig()
        r.model.write("ls")
        r.model.write(" -l\r")
        r.backend.awaitTyped("ls -l\r")
    }

    @Test
    fun aPasteIsPlainUntilTheProgramAsksForBrackets() {
        val r = rig()
        assertTrue(r.model.paste("a\nb", submit = false))
        r.backend.awaitTyped("a\rb")
        r.output("$ESC[?2004h")
        assertTrue(r.model.paste("c", submit = true))
        r.backend.awaitTyped("a\rb$ESC[200~c$ESC[201~\r")
    }

    @Test
    fun aPastedEscapeCantEndTheBracket() {
        val r = rig()
        r.output("$ESC[?2004h")
        r.model.paste("x$ESC[201~y", submit = false)
        r.backend.awaitTyped("$ESC[200~x[201~y$ESC[201~")
    }

    @Test
    fun anEmptyPasteIsTakenAndSendsNothing() {
        val r = rig()
        assertTrue(r.model.paste("", submit = false))
        r.model.write("next")
        r.backend.awaitTyped("next")
    }

    @Test
    fun anEndedSessionTakesNothing() {
        val r = rig()
        r.exit(0)
        assertFalse(r.model.paste("x", submit = false))
        r.model.write("y")
        assertEquals("", r.backend.typed())
    }

    @Test
    fun keysFollowTheProgramsModes() {
        val r = rig()
        assertTrue(r.model.key(KeyEvent.KEYCODE_DPAD_UP))
        r.backend.awaitTyped("$ESC[A")
        r.output("$ESC[?1h")
        r.model.key(KeyEvent.KEYCODE_DPAD_UP)
        r.backend.awaitTyped("$ESC[A${ESC}OA")
    }

    @Test
    fun aKeyCarriesItsModifiers() {
        val r = rig()
        r.model.key(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.META_SHIFT_ON)
        r.backend.awaitTyped("$ESC[1;2A")
    }

    @Test
    fun aKeyWithoutAnEncodingSendsNothing() {
        val r = rig()
        assertFalse(r.model.key(KeyEvent.KEYCODE_VOLUME_UP))
        r.model.write("next")
        r.backend.awaitTyped("next")
    }

    @Test
    fun mouseTrackingFollowsTheProgram() {
        val r = rig()
        assertFalse(r.model.mouseTracking)
        r.output("$ESC[?1000h")
        assertTrue(r.model.mouseTracking)
        r.output("$ESC[?1000l")
        assertFalse(r.model.mouseTracking)
    }

    @Test
    fun aResetClearsTheProgramsModes() {
        val r = rig()
        r.output("$ESC[?1000h$ESC[?1h$ESC[?2004h")
        r.model.reset()
        assertFalse(r.model.mouseTracking)
        r.model.paste("p", submit = false)
        r.model.key(KeyEvent.KEYCODE_DPAD_UP)
        r.backend.awaitTyped("p$ESC[A")
    }

    private fun Rig.themed(colors: Map<String, String>) = fixture.engine.defaultPalette.with(colors).also { model.setTheme(it) }

    @Test
    fun theThemeAnswersAProgramsColourQueries() {
        val r = rig()
        r.themed(mapOf("background" to "#1e1e2e", "foreground" to "#cdd6f4", "cursor" to "#f5e0dc"))
        r.output("$ESC]10;?$BEL$ESC]11;?$BEL$ESC]12;?$BEL")
        r.backend.awaitTyped("$ESC]10;rgb:cdcd/d6d6/f4f4$BEL$ESC]11;rgb:1e1e/1e1e/2e2e$BEL$ESC]12;rgb:f5f5/e0e0/dcdc$BEL")
    }

    @Test
    fun aThemeSetBeforeTheFirstResizeApplies() {
        val backend = Backend()
        val model = fixture.engine.model(backend, 100, "test-version")
        model.setTheme(fixture.engine.defaultPalette.with(mapOf("background" to "#1e1e2e")))
        model.resize(80, 24, 10, 20)
        val query = "$ESC]11;?$BEL".toByteArray()
        backend.sink.onOutput(query, 0, query.size)
        fixture.pump(model)
        backend.awaitTyped("$ESC]11;rgb:1e1e/1e1e/2e2e$BEL")
        backend.sink.onExit(0, null)
        fixture.pump(model)
    }

    @Test
    fun aThemeBelongsToItsModelAlone() {
        val a = rig()
        val b = rig()
        a.themed(mapOf("background" to "#1e1e2e"))
        b.themed(mapOf("background" to "#eff1f5"))
        a.output("$ESC]11;?$BEL")
        b.output("$ESC]11;?$BEL")
        a.backend.awaitTyped("$ESC]11;rgb:1e1e/1e1e/2e2e$BEL")
        b.backend.awaitTyped("$ESC]11;rgb:efef/f1f1/f5f5$BEL")
    }

    @Test
    fun aThemeDropsColoursTheProgramSetAndAResetReturnsToIt() {
        val r = rig()
        val before = r.events.colorChanges
        r.output("$ESC]11;#102030$BEL")
        assertTrue(r.events.colorChanges > before)
        r.themed(mapOf("background" to "#1e1e2e"))
        r.output("$ESC]11;?$BEL")
        r.backend.awaitTyped("$ESC]11;rgb:1e1e/1e1e/2e2e$BEL")

        r.output("$ESC]11;#102030$BEL")
        r.model.reset()
        r.output("$ESC]11;?$BEL")
        r.backend.awaitTyped("$ESC]11;rgb:1e1e/1e1e/2e2e$BEL$ESC]11;rgb:1e1e/1e1e/2e2e$BEL")
    }

    @Test
    fun aProgramAsksTheVersion() {
        val r = rig(version = "pocketnix-1.2")
        r.output("$ESC[>0q")
        r.backend.awaitTyped("${ESC}P>|pocketnix-1.2$ESC\\")
    }

    @Test
    fun anEndIsToldOnceAfterTheOutputQueuedBeforeIt() {
        val r = rig()
        val late = "late".toByteArray()
        r.backend.sink.onOutput(late, 0, late.size)
        r.exit(3)
        assertFalse(r.model.running)
        assertEquals(1, r.events.finished)
        assertTrue("late" in r.model.transcript(Screen.ACTIVE))
        r.exit(3)
        assertEquals(1, r.events.finished)
    }

    @Test
    fun anEndsReasonIsInTheTranscript() {
        val r = rig()
        r.exit(null, "the reason given")
        assertTrue("the reason given" in r.model.transcript(Screen.ACTIVE))
    }

    @Test
    fun outputAfterTheEndIsRefused() {
        val r = rig()
        r.exit(0)
        val text = "x".toByteArray()
        assertFalse(r.backend.sink.onOutput(text, 0, text.size))
    }

    @Test
    fun finishAsksTheBackendAndTheSessionRunsUntilItReports() {
        val r = rig()
        r.model.finish()
        assertEquals(1, r.backend.closes)
        assertEquals(0, r.backend.disconnects)
        assertTrue(r.model.running)
        r.exit(null)
        assertFalse(r.model.running)
    }

    @Test
    fun disconnectAsksTheBackendAndTheSessionRunsUntilItReports() {
        val r = rig()
        r.model.disconnect()
        assertEquals(1, r.backend.disconnects)
        assertEquals(0, r.backend.closes)
        assertTrue(r.model.running)
        r.exit(null, "lost")
        assertFalse(r.model.running)
    }

    @Test
    fun finishingAnEndedSessionAsksNothingMore() {
        val r = rig()
        r.exit(0)
        val closes = r.backend.closes
        r.model.finish()
        r.model.disconnect()
        assertEquals(closes, r.backend.closes)
        assertEquals(0, r.backend.disconnects)
    }

    // A throw here is a throw on the main thread, which powers off the VM.
    @Test
    fun garbageDoesntThrow() {
        val random = Random(0x7e57)
        val alphabet = "$ESC$ESC[]P?;:0123456789mhlJKHq_\\\u0007\r\n\u0090\u009b\u009dabc"
        val r = rig()
        repeat(300) { i ->
            val bytes = if (i % 2 == 0) {
                ByteArray(4096).also(random::nextBytes)
            } else {
                String(CharArray(4096) { alphabet[random.nextInt(alphabet.length)] }).toByteArray()
            }
            r.backend.sink.onOutput(bytes, 0, bytes.size)
            fixture.pump(r.model)
            if (i % 50 == 0) r.model.resize(10 + random.nextInt(100), 2 + random.nextInt(50), 10, 20)
            r.model.transcript(Screen.ACTIVE)
            r.model.rows(Screen.MAIN)
            r.model.hyperlinks(Screen.ACTIVE)
        }
        assertTrue(r.model.running)
    }
}
