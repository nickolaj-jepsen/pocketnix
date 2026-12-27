package dev.nickolaj.pocketnix.terminal.ghostty

import android.content.Context
import android.graphics.Typeface
import android.view.View
import dev.nickolaj.pocketnix.terminal.TerminalModel
import dev.nickolaj.pocketnix.terminal.TerminalSurface

/** A [TerminalSurface] on a [GhosttyView]; it draws only [GhosttyModel]s. */
internal class GhosttySurface(context: Context, client: TerminalSurface.Client) : TerminalSurface {
    private val terminal = GhosttyView(context, client)

    override val view: View get() = terminal

    override val model: TerminalModel? get() = terminal.model

    override fun attach(model: TerminalModel) = terminal.attach(model as GhosttyModel)

    override fun detach() = terminal.detach()

    override fun screenChanged() = terminal.screenChanged()

    override fun setTextSize(px: Int) = terminal.setTextSize(px)

    override fun setTypeface(typeface: Typeface) = terminal.setTypeface(typeface)

    override fun settle() = terminal.settle()

    override fun typeKey(keyCode: Int) = terminal.typeKey(keyCode)

    override fun typeCodePoint(codePoint: Int) = terminal.typeCodePoint(codePoint)

    override fun hyperlinkAt(x: Float, y: Float): String? = terminal.hyperlinkAt(x, y)

    override val storedSelection: String? get() = terminal.selection.stored

    override fun clearStoredSelection() {
        terminal.selection.stored = null
    }

    override fun clearSelection(): Boolean = terminal.selection.active.also { terminal.selection.stop() }

    override fun select(startRow: Int, startColumn: Int, endRow: Int, endColumn: Int): String? = terminal.copyCells(startRow, startColumn, endRow, endColumn)

    override val jumpsToPrompts: Boolean get() = true

    override fun jumpToPrompt(delta: Int) = terminal.jumpToPrompt(delta)
}
