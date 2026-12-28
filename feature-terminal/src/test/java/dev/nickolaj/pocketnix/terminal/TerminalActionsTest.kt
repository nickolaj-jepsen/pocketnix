package dev.nickolaj.pocketnix.terminal

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.agent.Forward
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.engine.ConsoleLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

private const val ESC = "\u001b"
private const val BEL = "\u0007"

/** What [TerminalActions] reads from a tab's model. */
class TerminalActionsTest {
    private val harness = FeatureHarness()
    private val shared = mutableListOf<Pair<String, String>>()
    private lateinit var tabs: Tabs
    private lateinit var tab: Tab
    private lateinit var sink: TerminalBackend.Sink

    private val backend = object : TerminalBackend {
        override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) {
            this@TerminalActionsTest.sink = sink
        }

        override fun write(data: ByteArray, offset: Int, count: Int) {}
        override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {}
        override fun close() {}
    }

    private val actions = TerminalActions(
        ContextWrapper(null),
        harness.scope,
        harness.control,
        object : TerminalLinks {
            override fun openUrl(url: String) {}
            override fun openDocument(path: String) {}
            override fun shareText(text: String, name: String) {
                shared += name to text
            }

            override fun listening() = emptyList<Forward>()
            override fun offerable() = emptySet<Int>()
            override suspend fun forward(port: Int) = error("no forwards here")
        }
    )

    @Before
    fun openTab() {
        tabs = Tabs(ContextWrapper(null), ConsoleLog().backend(), "test")
        tab = tabs.open(Tab.Kind.Pty("shell"), backend)
    }

    @After
    fun tearDown() = harness.close()

    private fun output(text: String) {
        val bytes = text.toByteArray()
        sink.onOutput(bytes, 0, bytes.size)
        tab.drainOutput()
    }

    @Test
    fun linksAreThePlainAndTheOscEightOnesNewestFirst() {
        output("https://example.org/old\r\n$ESC]8;;https://example.org/osc$BEL" + "text$ESC]8;;$BEL\r\n")
        assertEquals(listOf("https://example.org/osc", "https://example.org/old"), actions.links(tab))
    }

    @Test
    fun aFullScreenProgramsLinksComeFirst() {
        output("https://example.org/shell\r\n$ESC[?1049hhttps://example.org/tui\r\n")
        assertEquals(listOf("https://example.org/tui", "https://example.org/shell"), actions.links(tab))
    }

    @Test
    fun aSelectionIsSharedAsText() {
        actions.shareSelection("picked")
        assertEquals(listOf("selection" to "picked"), shared)
    }

    @Test
    fun theTranscriptSharedIsTheShellsEvenUnderAFullScreenProgram() {
        output("shell-text\r\n$ESC[?1049htui-text")
        actions.shareTranscript(tab)
        assertEquals(listOf("transcript" to "shell-text"), shared)
    }
}
