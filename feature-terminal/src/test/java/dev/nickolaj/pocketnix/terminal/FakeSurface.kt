package dev.nickolaj.pocketnix.terminal

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Typeface
import android.view.View
import dev.nickolaj.pocketnix.terminal.termux.TermuxEngine

/** A [TerminalSurface] that draws nothing and counts what it's told. */
internal class FakeSurface(
    /** What the view would call at a touch or a draw. */
    val client: TerminalSurface.Client? = null
) : TerminalSurface {
    var draws = 0
    var repaints = 0
    var textPx = 0
    var selecting = false

    @Volatile var windowFocus = false

    /** What the phone's keyboard still composes, typed at a [settle], and what was typed through the surface. */
    var composing = ""
    val typed = StringBuilder()

    override val view: View = object : View(ContextWrapper(null)) {
        override fun hasWindowFocus() = windowFocus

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

    override fun setTextSize(px: Int) {
        textPx = px
    }

    override fun setTypeface(typeface: Typeface) = Unit

    override fun settle() {
        typed.append(composing)
        composing = ""
    }

    override fun typeKey(keyCode: Int) {
        typed.append("<$keyCode>")
    }

    override fun typeCodePoint(codePoint: Int) {
        typed.appendCodePoint(codePoint)
    }

    override fun hyperlinkAt(x: Float, y: Float): String? = null
    override val storedSelection: String? = null
    override fun clearStoredSelection() = Unit
    override fun clearSelection() = selecting.also { selecting = false }
    override fun select(startRow: Int, startColumn: Int, endRow: Int, endColumn: Int): String? = null
    override val jumpsToPrompts = false
    override fun jumpToPrompt(delta: Int) = Unit
}

/** Termux's models, in [FakeSurface]s, which need no screen. */
internal class FakeEngine(override val id: String) : TerminalEngine by TermuxEngine {
    val made = mutableListOf<FakeSurface>()

    override fun surface(context: Context, client: TerminalSurface.Client): TerminalSurface = FakeSurface(client).also { made += it }
}
