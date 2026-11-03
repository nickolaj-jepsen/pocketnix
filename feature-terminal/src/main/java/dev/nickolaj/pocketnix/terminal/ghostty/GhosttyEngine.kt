package dev.nickolaj.pocketnix.terminal.ghostty

import android.content.Context
import dev.nickolaj.pocketnix.terminal.TerminalBackend
import dev.nickolaj.pocketnix.terminal.TerminalEngine
import dev.nickolaj.pocketnix.terminal.TerminalModel
import dev.nickolaj.pocketnix.terminal.TerminalPalette
import dev.nickolaj.pocketnix.terminal.TerminalSurface

/** Ghostty's emulator, libghostty-vt. It has no renderer, and this engine has no view: its tabs run unseen, read through their transcripts. */
object GhosttyEngine : TerminalEngine {
    override val id = "ghostty"

    /** Whether this build carries the native library; without it, nothing else here may be called. */
    val available: Boolean get() = GhosttyNative.available

    override val defaultPalette: TerminalPalette by lazy {
        val native = checkNotNull(GhosttyNative.defaultPalette()) { "no native terminal" }
        TerminalPalette(native.copyOf(INDEXED_COLORS), native[INDEXED_COLORS], native[INDEXED_COLORS + 1], native[INDEXED_COLORS + 2])
    }

    override fun model(backend: TerminalBackend, scrollbackRows: Int, version: String): TerminalModel = GhosttyModel(backend, scrollbackRows, version)

    override fun surface(context: Context, client: TerminalSurface.Client): TerminalSurface = throw UnsupportedOperationException("the ghostty engine has no view")

    /** `ghostty_shim.h`'s `PN_PALETTE_INDEXED`: where a native palette's default colours start. */
    internal const val INDEXED_COLORS = 256
}
