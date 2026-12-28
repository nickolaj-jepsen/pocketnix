package dev.nickolaj.pocketnix.terminal.termux

import android.content.Context
import dev.nickolaj.pocketnix.terminal.TerminalBackend
import dev.nickolaj.pocketnix.terminal.TerminalEngine
import dev.nickolaj.pocketnix.terminal.TerminalPalette
import dev.nickolaj.pocketnix.terminal.TerminalSurface

/** The vendored Termux emulator and view. */
object TermuxEngine : TerminalEngine {
    override val id = "termux"
    override val resetErases = false
    override val defaultPalette: TerminalPalette get() = termuxDefaultPalette

    override fun model(backend: TerminalBackend, scrollbackRows: Int, version: String) = TermuxModel(backend, scrollbackRows, version)

    override fun surface(context: Context, client: TerminalSurface.Client): TerminalSurface = TermuxSurface(context, client)
}
