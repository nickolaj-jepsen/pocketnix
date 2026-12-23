package dev.nickolaj.pocketnix.terminal

import android.content.ContextWrapper
import android.graphics.Typeface
import android.view.View

/** A [TerminalSurface] that draws nothing and counts what it's told. */
internal class FakeSurface : TerminalSurface {
    var draws = 0
    var repaints = 0

    override val view: View = object : View(ContextWrapper(null)) {
        override fun invalidate() {
            repaints++
        }
    }

    override var model: TerminalModel? = null
        private set

    override fun attach(model: TerminalModel) {
        this.model = model
    }

    override fun detach() {
        model = null
    }

    override fun screenChanged() {
        draws++
    }

    override fun setTextSize(px: Int) = Unit
    override fun setTypeface(typeface: Typeface) = Unit
    override fun typeKey(keyCode: Int) = Unit
    override fun typeCodePoint(codePoint: Int) = Unit
    override fun hyperlinkAt(x: Float, y: Float): String? = null
    override val storedSelection: String? = null
    override fun clearStoredSelection() = Unit
    override fun clearSelection() = false
    override fun select(startRow: Int, startColumn: Int, endRow: Int, endColumn: Int): String? = null
    override val jumpsToPrompts = false
    override fun jumpToPrompt(delta: Int) = Unit
}
