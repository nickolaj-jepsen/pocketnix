package dev.nickolaj.pocketnix.terminal

import android.content.Context
import android.content.ContextWrapper
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.terminal.ghostty.GhosttyEngine
import dev.nickolaj.pocketnix.terminal.termux.TermuxEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class TabsEngineTest {
    // Another engine than the console's, on Termux's models so the test needs no native library.
    private object Other : TerminalEngine by TermuxEngine {
        override val id = "other"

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
        val second = open(Other)
        assertSame(TermuxEngine, first.engine)
        assertSame(Other, second.engine)
    }

    @Test
    fun theConsoleRunsTheScreensEngineWhateverNewTabsDo() {
        open(Other)
        assertSame(TermuxEngine, tabs.console.engine)
    }

    @Test
    fun aTabOfAnotherEngineCanBeSelected() {
        val first = open(TermuxEngine)
        val other = open(Other)
        assertEquals(other.id, tabs.current().id)
        tabs.select(first.id)
        assertEquals(first.id, tabs.current().id)
        tabs.select(other.id)
        assertEquals(other.id, tabs.current().id)
    }

    @Test
    fun closingTheShownTabGoesToTheLastWhateverItsEngine() {
        val shown = open(TermuxEngine)
        val other = open(Other)
        tabs.select(shown.id)
        tabs.close(shown.id)
        assertEquals(other.id, tabs.current().id)
    }

    @Test
    fun aReopenedTabKeepsItsEngine() {
        val backend = Idle()
        val tab = open(Other, backend)
        backend.sink!!.onExit(0, null)
        tab.drainOutput()
        next = TermuxEngine
        assertSame(Other, tabs.reopen(tab.id, Idle())!!.engine)
    }

    @Test
    fun anEngineIsChosenByItsIdAndAnythingElseIsTermux() {
        assertSame(TermuxEngine, terminalEngine(TermuxEngine.id))
        assertSame(TermuxEngine, terminalEngine("nonsense"))
        assertSame(GhosttyEngine, terminalEngine(GhosttyEngine.id, ghosttyAvailable = true))
        // Without the ghostty library.
        assertSame(TermuxEngine, terminalEngine(GhosttyEngine.id, ghosttyAvailable = false))
    }
}
