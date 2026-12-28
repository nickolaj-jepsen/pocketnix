package dev.nickolaj.pocketnix.terminal

import android.content.Context
import dev.nickolaj.pocketnix.terminal.ghostty.GhosttyEngine
import dev.nickolaj.pocketnix.terminal.termux.TermuxEngine

/** A terminal emulator and the view that draws it: a surface draws only its own engine's models. */
interface TerminalEngine {
    /** Names it: the `terminal.engine` knob's value, and the contract test's run. */
    val id: String

    /** Whether [TerminalModel.reset] erases the text and the scrollback too. */
    val resetErases: Boolean

    /** The colours a model starts with. */
    val defaultPalette: TerminalPalette

    /** A model over [backend], which starts at its first resize; [scrollbackRows] bounds its scrollback, [version] answers a program's XTVERSION. */
    fun model(backend: TerminalBackend, scrollbackRows: Int, version: String): TerminalModel

    /** A view for a tab to show in. */
    fun surface(context: Context, client: TerminalSurface.Client): TerminalSurface
}

/** The engines the `terminal.engine` knob chooses from. */
val TERMINAL_ENGINES: List<TerminalEngine> = listOf(TermuxEngine, GhosttyEngine)

/** The engine named [id], or Termux for one this build can't run; [ghosttyAvailable] is whether this build carries the ghostty library. */
fun terminalEngine(id: String, ghosttyAvailable: Boolean = GhosttyEngine.available): TerminalEngine = when {
    id == GhosttyEngine.id && ghosttyAvailable -> GhosttyEngine
    else -> TermuxEngine
}
