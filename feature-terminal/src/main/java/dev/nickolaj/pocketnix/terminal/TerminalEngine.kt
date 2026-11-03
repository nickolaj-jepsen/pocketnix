package dev.nickolaj.pocketnix.terminal

import android.content.Context

/** A terminal emulator and the view that draws it: a surface draws only its own engine's models. */
interface TerminalEngine {
    /** Names it in the contract test's runs. */
    val id: String

    /** The colours a model starts with. */
    val defaultPalette: TerminalPalette

    /** A model over [backend], which starts at its first resize; [scrollbackRows] bounds its scrollback, [version] answers a program's XTVERSION. */
    fun model(backend: TerminalBackend, scrollbackRows: Int, version: String): TerminalModel

    /** The view tabs show in, one per screen. */
    fun surface(context: Context, client: TerminalSurface.Client): TerminalSurface
}
