package dev.nickolaj.pocketnix.terminal

import android.content.Context
import android.content.ContextWrapper
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.terminal.ghostty.GhosttyEngine
import dev.nickolaj.pocketnix.terminal.termux.TermuxEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TabsEngineTest {
    // Another engine than the screen's, on Termux's models so the test needs no native library.
    private object Unseen : TerminalEngine by TermuxEngine {
        override val id = "unseen"

        override fun surface(context: Context, client: TerminalSurface.Client): TerminalSurface = error("no surface")
    }

    private class Idle : TerminalBackend {
        var sink: TerminalBackend.Sink? = null

        override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) {
            this.sink = sink
        }

        override fun write(data: ByteArray, offset: Int, count: Int) = Unit
        override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) = Unit
        override fun close() = Unit
    }

    private var next: TerminalEngine = TermuxEngine
    private val tabs = Tabs(ContextWrapper(null), ConsoleLog().backend(), "test", tabEngine = { next })
    private val shell = Tab.Kind.Pty("shell")

    private fun open(engine: TerminalEngine, backend: Idle = Idle()): Tab {
        next = engine
        return tabs.open(shell, backend)
    }

    @Test
    fun aNewTabRunsTheEngineAskedForThenAndTheOthersKeepTheirs() {
        val first = open(TermuxEngine)
        val second = open(Unseen)
        assertSame(TermuxEngine, first.engine)
        assertSame(Unseen, second.engine)
    }

    @Test
    fun theConsoleRunsTheScreensEngineWhateverNewTabsDo() {
        open(Unseen)
        assertSame(TermuxEngine, tabs.console.engine)
    }

    @Test
    fun aTabTheScreenCantDrawRunsUnseenAndTheKeysStayWithTheOneShown() {
        val shown = open(TermuxEngine)
        val unseen = open(Unseen)
        assertEquals(shown.id, tabs.current().id)
        tabs.select(unseen.id)
        assertEquals(shown.id, tabs.current().id)
        assertTrue(unseen in tabs.all())
    }

    @Test
    fun closingTheShownTabSkipsATabTheScreenCantDraw() {
        val shown = open(TermuxEngine)
        open(Unseen)
        tabs.close(shown.id)
        assertEquals(tabs.console.id, tabs.current().id)
    }

    @Test
    fun aReopenedTabKeepsItsEngine() {
        val backend = Idle()
        val tab = open(Unseen, backend)
        backend.sink!!.onExit(0, null)
        tab.drainOutput()
        next = TermuxEngine
        assertSame(Unseen, tabs.reopen(tab.id, Idle())!!.engine)
    }

    @Test
    fun anEngineIsChosenByItsIdAndAnythingElseIsTermux() {
        assertSame(TermuxEngine, terminalEngine(TermuxEngine.id))
        assertSame(TermuxEngine, terminalEngine("nonsense"))
        assertSame(if (GhosttyEngine.available) GhosttyEngine else TermuxEngine, terminalEngine(GhosttyEngine.id))
    }
}
