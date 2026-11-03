package dev.nickolaj.pocketnix.terminal.termux

import com.termux.terminal.TerminalColors
import com.termux.terminal.TextStyle
import dev.nickolaj.pocketnix.terminal.TerminalPalette

/** Termux's own default colours. */
internal val termuxDefaultPalette: TerminalPalette = TerminalColors.COLOR_SCHEME.mDefaultColors.let { d ->
    TerminalPalette(
        d.copyOf(TextStyle.COLOR_INDEX_FOREGROUND),
        d[TextStyle.COLOR_INDEX_FOREGROUND],
        d[TextStyle.COLOR_INDEX_BACKGROUND],
        d[TextStyle.COLOR_INDEX_CURSOR]
    )
}

/** [this] as `TerminalColors.setDefaults` takes it. */
internal fun TerminalPalette.forTermux(): IntArray = indexed.copyOf(TextStyle.NUM_INDEXED_COLORS).also {
    it[TextStyle.COLOR_INDEX_FOREGROUND] = foreground
    it[TextStyle.COLOR_INDEX_BACKGROUND] = background
    it[TextStyle.COLOR_INDEX_CURSOR] = cursor
}
