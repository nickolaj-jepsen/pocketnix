package dev.nickolaj.pocketnix.terminal

import android.view.KeyEvent
import dev.nickolaj.pocketnix.terminal.TerminalModel.Screen
import dev.nickolaj.pocketnix.terminal.ghostty.GhosttyEngine
import dev.nickolaj.pocketnix.terminal.ghostty.GhosttyModel
import dev.nickolaj.pocketnix.terminal.termux.TermuxEngine
import dev.nickolaj.pocketnix.terminal.termux.TermuxModel
import java.io.ByteArrayOutputStream
import java.util.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

private const val ESC = "\u001b"
private const val BEL = "\u0007"

/** What any [TerminalModel] promises, on the JVM; this test's thread stands in for the main thread. */
@RunWith(Parameterized::class)
class TerminalModelContractTest(private val fixture: Fixture) {
    /**
     * An [engine], whether this run has it, and how to run on this thread what the real main thread would; [deviceAttributes]
     * is its answer to `CSI c`.
     */
    class Fixture(val engine: TerminalEngine, val deviceAttributes: String, val available: () -> Boolean = { true }, val pump: (TerminalModel) -> Unit) {
        override fun toString() = engine.id
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun engines() = listOf(
            Fixture(TermuxEngine, "$ESC[?64;1;2;4;6;9;15;18;21;22c") { (it as TermuxModel).drainOutput() },
            Fixture(GhosttyEngine, "$ESC[?62;22;52c", GhosttyEngine::available) { (it as GhosttyModel).drainOutput() }
        )
    }

    // Outside `nix run .#gradle` there's no host build of the native library.
    @Before
    fun engineIsHere() = assumeTrue("no native library for ${fixture.engine.id}", fixture.available())

    private class Backend : TerminalBackend {
        @Volatile lateinit var sink: TerminalBackend.Sink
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

        /** Holds for as long as a stray write would take to arrive, checking nothing beyond [want] does. */
        fun assertTypedStays(want: String) {
            val until = System.currentTimeMillis() + 200
            while (System.currentTimeMillis() < until) {
                assertEquals(want, typed())
                Thread.sleep(5)
            }
        }
    }

    private class Events : TerminalModel.Listener {
        var atFinished: () -> Unit = {}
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
            atFinished()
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

        override fun colorsChanged() {
            colorChanges++
        }
    }

    private inner class Rig(columns: Int, rows: Int, version: String, scrollback: Int) {
        val backend = Backend()
        val events = Events()
        val model = fixture.engine.model(backend, scrollback, version).also {
            it.listener = events
            it.resize(columns, rows, 10, 20)
        }

        /** The backend delivers [output]; the main thread takes it in. */
        fun output(output: String) {
            val bytes = output.toByteArray()
            backend.sink.onOutput(bytes, 0, bytes.size)
            fixture.pump(model)
        }

        /** The backend delivers [output] as replay; the main thread takes it in. */
        fun replay(output: String) {
            val bytes = output.toByteArray()
            backend.sink.onReplay(bytes, 0, bytes.size)
            fixture.pump(model)
        }

        /** The session ends as the backend reports it. */
        fun exit(status: Int?, reason: String? = null) {
            backend.sink.onExit(status, reason)
            fixture.pump(model)
        }
    }

    private val rigs = mutableListOf<Rig>()

    private fun rig(columns: Int = 40, rows: Int = 6, version: String = "test-version", scrollback: Int = 100) = Rig(columns, rows, version, scrollback).also { rigs += it }

    @After
    fun endSessions() = rigs.forEach { if (it.model.running) it.exit(0) }

    @Test
    fun theCountersCountGuestOutputAndNotTheEndsBanner() {
        val r = rig()
        val counters = r.model.counters
        assertEquals(0L, counters.bytesAppended)
        assertEquals(0L, counters.lastAppendAtNs)
        r.output("hello\r\n")
        assertEquals(7L, counters.bytesAppended)
        assertEquals(1L, counters.appends)
        assertTrue(counters.appendNs > 0)
        val last = counters.lastAppendAtNs
        assertTrue(last > 0)
        r.exit(0)
        assertEquals(7L, counters.bytesAppended)
        assertEquals(last, counters.lastAppendAtNs)
    }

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
        assertEquals("a row's blank end is no text", "next", rows[2].text)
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
    fun aHalfWrittenEscapeSequenceDoesntStopReadingTheMainScreenUnderTheAlternate() {
        val r = rig()
        r.output("before\r\n$ESC[?1049h$ESC[3")
        assertEquals("before", r.model.transcript(Screen.MAIN))
        assertEquals("before", r.model.rows(Screen.MAIN).first().text.trimEnd())
        r.output("1mafter")
        assertEquals("after", r.model.transcript(Screen.ACTIVE))
    }

    @Test
    fun aHalfWrittenStringUnderTheAlternateSurvivesReadingTheMainScreen() {
        val r = rig()
        r.output("before\r\n$ESC[?1049h$ESC]2;half")
        assertEquals("before", r.model.transcript(Screen.MAIN))
        r.output("-way$BEL")
        assertEquals("half-way", r.model.title)
    }

    // A theme mustn't cost the program its half-written sequence, which the colours going through the stream could.
    @Test
    fun aThemeAppliedInsideASequenceLeavesItWhole() {
        val r = rig()
        r.output("$ESC]11;#102030$BEL")
        r.output("$ESC[3")
        r.themed(mapOf("background" to "#1e1e2e"))
        r.output("1mafter")
        assertEquals("after", r.model.transcript(Screen.ACTIVE))
        r.output("$ESC]11;?$BEL")
        r.backend.awaitTyped("$ESC]11;rgb:1e1e/1e1e/2e2e$BEL")
    }

    @Test
    fun aTranscriptIsTrimmedAtBothEnds() {
        val r = rig()
        r.output("   indented  \r\n  next\r\n")
        assertEquals("indented\n  next", r.model.transcript(Screen.ACTIVE))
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

        r.output("$ESC[?1049h$ESC[Htui-text")
        assertTrue(r.model.alternateScreen)
        assertEquals("tui-text", r.model.transcript(Screen.ACTIVE))
        assertEquals(0, r.model.scrollbackRows(Screen.ACTIVE))
        assertEquals("tui-text", r.model.rows(Screen.ACTIVE).first().text.trimEnd())
        assertEquals(6, r.model.rows(Screen.ACTIVE).size)
        assertEquals(15, r.model.scrollbackRows(Screen.MAIN))
        assertEquals(21, r.model.rows(Screen.MAIN).size)
        assertEquals("shell1", r.model.rows(Screen.MAIN).first().text.trimEnd())
        val main = r.model.transcript(Screen.MAIN)
        assertTrue(main, main.startsWith("shell1\n"))
        assertTrue(main, main.endsWith("shell20"))
        assertFalse(main, "tui-text" in main)

        r.output("$ESC[?1049l")
        assertFalse(r.model.alternateScreen)
        assertFalse("tui-text" in r.model.transcript(Screen.ACTIVE))
    }

    @Test
    fun theMainScreenUnderTheAlternateKeepsAllItsScrollback() {
        val r = rig(columns = 80, rows = 24, scrollback = 6000)
        for (batch in (0 until 5000).chunked(200)) r.output(batch.joinToString("") { "line$it\r\n" })
        r.output("$ESC[?1049htui")
        assertEquals(4977, r.model.scrollbackRows(Screen.MAIN))
        assertEquals("line0", r.model.rows(Screen.MAIN).first().text.trimEnd())
        assertTrue(r.model.transcript(Screen.MAIN).startsWith("line0\nline1\n"))
    }

    // The alternate screen has three ways in, and the primary reads the same under any.
    @Test
    fun theMainScreenReadsUnderEveryAlternate() {
        for (mode in listOf(47, 1047, 1049)) {
            val r = rig()
            r.output("shell\r\n$ESC[?${mode}htui")
            assertTrue("$mode", r.model.alternateScreen)
            assertEquals("$mode", "tui", r.model.transcript(Screen.ACTIVE))
            assertEquals("$mode", "shell", r.model.transcript(Screen.MAIN))
        }
    }

    // A program can go back to the shell's screen and return between two reads.
    @Test
    fun aSecondReadOfTheMainScreenSeesWhatChangedSinceTheFirst() {
        val r = rig()
        r.output("shell\r\n$ESC[?1049htui")
        assertEquals("shell", r.model.transcript(Screen.MAIN))
        r.output("$ESC[?1049lmore$ESC[?1049h")
        assertEquals("shell\nmore", r.model.transcript(Screen.MAIN))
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
    fun aLinkUnderTheAlternateKeepsItsPlace() {
        val r = rig(rows = 2)
        r.output("$ESC]8;;https://example.org/x$BEL" + "link$ESC]8;;$BEL\r\none\r\ntwo\r\n$ESC[?1049h")
        assertEquals(listOf(LinkAt("https://example.org/x", -2, 0)), r.model.hyperlinks(Screen.MAIN))
    }

    @Test
    fun aWrappedLinkIsOneLink() {
        val r = rig(columns = 4)
        r.output("$ESC]8;;https://example.org/x$BEL" + "abcdefgh$ESC]8;;$BEL")
        assertEquals(listOf(LinkAt("https://example.org/x", 0, 0)), r.model.hyperlinks(Screen.ACTIVE))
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
    fun aHeldFrameTellsNothingUntilItsReleasedOrTheTerminalIsReset() {
        for (release in listOf("$ESC[?2026l", "${ESC}c")) {
            val r = rig()
            r.output("$ESC[?20")
            r.output("26h")
            val before = r.events.screenChanges
            r.output("a")
            assertEquals(before, r.events.screenChanges)
            r.output(release)
            assertEquals(before + 1, r.events.screenChanges)
            r.output("b")
            assertEquals(before + 2, r.events.screenChanges)
        }
    }

    @Test
    fun aFrameReleasedAndHeldAgainInOneBatchIsTold() {
        val r = rig()
        r.output("$ESC[?2026h")
        val before = r.events.screenChanges
        r.output("a$ESC[?2026l$ESC[?2026hb")
        assertEquals(before + 1, r.events.screenChanges)
        r.output("c")
        assertEquals("held again", before + 1, r.events.screenChanges)
    }

    @Test
    fun theSmallestTerminalTakesWideText() {
        val r = rig(columns = 1, rows = 1)
        r.output("\u6f22abc\r\n")
        r.model.resize(2, 1, 1, 1)
        r.model.resize(1, 1, 1, 1)
        assertTrue(r.model.running)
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

    // Each is a call into Android for a few bytes of output, on the main thread, and the later one replaces the earlier.
    @Test
    fun aBatchMakesOneCopyAndOneNotificationTheLastOfEach() {
        val r = rig()
        r.output("$ESC]52;c;Zmlyc3Q=$BEL$ESC]9;first$BEL$ESC]52;c;bGFzdA==$BEL$ESC]777;notify;Build;last$BEL")
        assertEquals(listOf("last"), r.events.copies)
        assertEquals(listOf("Build" to "last"), r.events.notifications)
        r.output("$ESC]52;c;bmV4dA==$BEL")
        assertEquals(listOf("last", "next"), r.events.copies)
        assertEquals(1, r.events.notifications.size)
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
        r.model.paste("x$ESC[201~y\u009b201~z", submit = false)
        r.model.write("|end")
        val deadline = System.currentTimeMillis() + 5_000
        while (!r.backend.typed().endsWith("|end")) {
            check(System.currentTimeMillis() < deadline) { "typed ${r.backend.typed()}" }
            Thread.sleep(5)
        }
        val typed = r.backend.typed().removeSuffix("|end")
        assertTrue(typed, typed.startsWith("$ESC[200~") && typed.endsWith("$ESC[201~"))
        val body = typed.removePrefix("$ESC[200~").removeSuffix("$ESC[201~")
        assertFalse("an escape between the brackets: $body", ESC in body)
        assertFalse("a C1 CSI between the brackets: $body", '\u009b' in body)
        assertEquals(1, Regex.escape("$ESC[201~").toRegex().findAll(typed).count())
    }

    @Test
    fun anEmptyPasteIsTakenAndSendsNothing() {
        val r = rig()
        r.output("$ESC[?2004h")
        assertTrue(r.model.paste("", submit = false))
        r.model.write("next")
        r.backend.awaitTyped("next")
    }

    @Test
    fun anEndedSessionTakesNothing() {
        val r = rig()
        r.model.write("before")
        r.backend.awaitTyped("before")
        r.exit(0)
        assertFalse(r.model.paste("x", submit = false))
        r.model.write("y")
        r.backend.assertTypedStays("before")
    }

    @Test
    fun aResizeAfterTheEndStaysHome() {
        val r = rig()
        r.exit(0)
        r.model.resize(50, 10, 10, 20)
        assertEquals(emptyList<List<Int>>(), r.backend.resizes)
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

    @Test
    fun aResetErasesTheTextWhereItsEngineSaysSo() {
        val r = rig()
        r.output("some text\r\n")
        r.model.reset()
        assertEquals(fixture.engine.resetErases, "some text" !in r.model.transcript(Screen.ACTIVE))
    }

    // Well over one's bound, with room for an engine that keeps whole pages of it.
    @Test
    fun scrollbackIsBounded() {
        val r = rig(columns = 40, rows = 6, scrollback = 100)
        for (batch in (0 until 20_000).chunked(500)) r.output(batch.joinToString("") { "line$it\r\n" })
        val kept = r.model.scrollbackRows(Screen.ACTIVE)
        assertTrue("$kept rows", kept in 1 until 10_000)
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
        // A reset goes back to the defaults, which a shared theme would have replaced.
        a.model.reset()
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
    fun aReplayIsShownAndItsQueriesAreNotAnswered() {
        val r = rig()
        r.themed(mapOf("background" to "#1e1e2e"))
        r.replay("replayed$ESC]11;?$BEL$ESC[c")
        assertEquals("replayed", r.model.transcript(Screen.ACTIVE))
        // Only the live queries' answers, in the other order: the replay's would come first.
        r.output("$ESC[c")
        r.backend.awaitTyped(fixture.deviceAttributes)
        r.output("$ESC]11;?$BEL")
        r.backend.awaitTyped("${fixture.deviceAttributes}$ESC]11;rgb:1e1e/1e1e/2e2e$BEL")
    }

    @Test
    fun aReplaySetsTheTitleButRingsNotifiesAndCopiesNothing() {
        val r = rig()
        val effects = "$BEL$ESC]9;done$BEL$ESC]52;c;aGVsbG8gY2xpcGJvYXJk$BEL"
        r.replay("$ESC]2;old title$BEL$effects")
        assertEquals("old title", r.model.title)
        assertEquals(0, r.events.bells)
        assertEquals(emptyList<Pair<String?, String>>(), r.events.notifications)
        assertEquals(emptyList<String>(), r.events.copies)
        r.output(effects)
        assertEquals(1, r.events.bells)
        assertEquals(listOf(null to "done"), r.events.notifications)
        assertEquals(listOf("hello clipboard"), r.events.copies)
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
    fun finishedSeesTheEnd() {
        val r = rig()
        var running: Boolean? = null
        var transcript = ""
        r.events.atFinished = {
            running = r.model.running
            transcript = r.model.transcript(Screen.ACTIVE)
        }
        r.exit(null, "the reason given")
        assertEquals(false, running)
        assertTrue(transcript, "the reason given" in transcript)
    }

    /** What shows of [output] on a screen of six rows once the session ended. */
    private fun shownAfterTheEnd(output: String): List<String> {
        val r = rig(columns = 20, rows = 6)
        r.output(output)
        r.exit(null, "bye")
        return r.model.transcript(Screen.ACTIVE).lines().filter { it.isNotBlank() }
    }

    @Test
    fun theEndGoesBelowTheTextWhereverTheProgramLeftTheCursor() {
        val six = (1..6).map { "row-$it" }
        val full = six.joinToString("\r\n")
        assertEquals("below a menu's cursor", listOf("row-1", "row-2", "row-3", "[bye]"), shownAfterTheEnd("row-1\r\nrow-2\r\nrow-3$ESC[1;3H"))
        assertEquals("on a full screen", six + "[bye]", shownAfterTheEnd("$full$ESC[2;1H"))
        assertEquals("under a region that scrolls alone", six + "[bye]", shownAfterTheEnd("$full$ESC[1;5r$ESC[5;1H"))
        assertEquals("in a region the cursor counts from", six + "[bye]", shownAfterTheEnd("$full$ESC[2;5r$ESC[?6h$ESC[1;1H"))
        assertEquals("on a full-screen program's screen, which has no scrollback", six.drop(1) + "[bye]", shownAfterTheEnd("$ESC[?1049h$ESC[H$full$ESC[3;1H"))
        assertEquals("on one with room", listOf("row-1", "[bye]"), shownAfterTheEnd("$ESC[?1049h$ESC[Hrow-1$ESC[1;1H"))
    }

    // Far over any queue, from another thread as a backend's, and then its end: none of it lost or after the end.
    @Test
    fun allOutputPrecedesTheEndAcrossThreads() {
        repeat(20) { round ->
            val r = rig(columns = 80, rows = 24, scrollback = 6000)
            val writer = Thread {
                repeat(5000) { i ->
                    val line = "%05d-0123456789012345678901234567890123\r\n".format(i).toByteArray()
                    r.backend.sink.onOutput(line, 0, line.size)
                }
                val last = "THE-LAST-LINE".toByteArray()
                r.backend.sink.onOutput(last, 0, last.size)
                r.backend.sink.onExit(0, "bye")
            }
            writer.start()
            val deadline = System.currentTimeMillis() + 30_000
            while (r.model.running) {
                check(System.currentTimeMillis() < deadline) { "round $round never ended" }
                fixture.pump(r.model)
            }
            writer.join()
            val transcript = r.model.transcript(Screen.ACTIVE)
            assertTrue("round $round: ${transcript.takeLast(200)}", Regex("THE-LAST-LINE\\s*.*bye").containsMatchIn(transcript))
            val chunks = transcript.lines().filter { Regex("""\d{5}-.*""").matches(it) }.map { it.take(5).toInt() }
            assertEquals("round $round", (0 until 5000).toList(), chunks)
        }
    }

    @Test
    fun anEndedSessionContinuesOnAnotherBackendKeepingItsScreen() {
        val r = rig(columns = 40, rows = 6)
        r.output("before-end\r\n")
        assertFalse("a running session doesn't resume", r.model.resume(Backend()))
        r.exit(null, "link lost")
        assertFalse(r.model.running)

        val next = Backend()
        assertTrue(r.model.resume(next))
        assertEquals("the new backend starts at the terminal's size", listOf(40, 6, 10, 20), next.started)
        assertTrue(r.model.running)
        val bytes = "after-resume\r\n".toByteArray()
        assertTrue(next.sink.onOutput(bytes, 0, bytes.size))
        fixture.pump(r.model)
        r.model.write("typed")
        next.awaitTyped("typed")
        val text = r.model.transcript(Screen.ACTIVE)
        assertTrue(text, "before-end" in text && "after-resume" in text)

        next.sink.onExit(0, null)
        fixture.pump(r.model)
        assertFalse(r.model.running)
        assertEquals("each end is told", 2, r.events.finished)
    }

    @Test
    fun aResumedSessionAnswersOnlyItsLiveQueries() {
        val r = rig()
        r.themed(mapOf("background" to "#1e1e2e"))
        r.replay("first-replay")
        r.output("first-live")
        r.exit(null, "link lost")
        val next = Backend()
        assertTrue(r.model.resume(next))
        val replay = "$ESC]11;?$BEL".toByteArray()
        val live = "$ESC[c".toByteArray()
        next.sink.onReplay(replay, 0, replay.size)
        next.sink.onOutput(live, 0, live.size)
        fixture.pump(r.model)
        next.awaitTyped(fixture.deviceAttributes)
    }

    @Test
    fun aReplayThatDoesntJoinStartsTheTerminalOver() {
        val r = rig(columns = 40, rows = 3)
        r.output((1..8).joinToString("") { "old-$it\r\n" })
        r.exit(null, "link lost")
        val next = Backend()
        assertTrue(r.model.resume(next))
        assertTrue(next.sink.onGap())
        val bytes = "new-content".toByteArray()
        assertTrue(next.sink.onOutput(bytes, 0, bytes.size))
        fixture.pump(r.model)
        for (screen in Screen.entries) {
            val text = r.model.transcript(screen)
            assertFalse(text, "old-" in text || "link lost" in text)
            assertTrue(text, "new-content" in text)
        }
    }

    @Test
    fun aNewSessionBelowACutOffOneInheritsItsTextAlone() {
        val r = rig(columns = 40, rows = 12)
        r.output("old-text$ESC]2;editor$BEL$ESC[?1000;1002;1004;1006;2004h$ESC[?1h$ESC[>1u\r\n\r\n\r\nunder-the-cursor$ESC[1;5H")
        assertTrue("the old program has the mouse", r.model.mouseTracking)
        r.exit(null, "gone")
        val next = Backend()
        assertTrue(r.model.resume(next))
        val below = TerminalBackend.below(r.model)
        next.sink.onReplay(below, 0, below.size)
        val bytes = "$ESC[Jnew-text".toByteArray()
        next.sink.onOutput(bytes, 0, bytes.size)
        fixture.pump(r.model)
        assertEquals(listOf("old-text", "under-the-cursor", "[gone]", "[New session]", "new-text"), r.model.transcript(Screen.ACTIVE).lines().filter { it.isNotBlank() })
        assertFalse(r.model.mouseTracking)
        assertTrue("${r.model.title}", r.model.title.isNullOrBlank())
        r.model.key(KeyEvent.KEYCODE_DPAD_UP)
        r.model.key(KeyEvent.KEYCODE_ESCAPE)
        r.model.paste("pasted", submit = false)
        next.awaitTyped("$ESC[A${ESC}pasted")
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
