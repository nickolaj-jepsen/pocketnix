package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.terminal.termux.TermuxEngine
import dev.nickolaj.pocketnix.terminal.termux.TermuxModel
import org.junit.Assert.assertEquals
import org.junit.Test

/** What only this engine's internals show: Termux answers no query for an indexed colour, so the contract can't see them. */
class TermuxModelTest {
    private object Idle : TerminalBackend {
        override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) {}
        override fun write(data: ByteArray, offset: Int, count: Int) {}
        override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {}
        override fun close() {}
    }

    @Test
    fun theThemesIndexedColoursReachTheEmulator() {
        val model = TermuxEngine.model(Idle, 100, "test") as TermuxModel
        model.resize(80, 24, 10, 20)
        model.setTheme(TermuxEngine.defaultPalette.with(mapOf("color3" to "#a6adc8")))
        assertEquals(0xffa6adc8.toInt(), model.session.emulator.mColors.mCurrentColors[3])
    }
}
