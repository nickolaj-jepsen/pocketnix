package dev.nickolaj.pocketnix.terminal

/**
 * The [TerminalSurface]s that have a model, on the main thread. A model is in one at a time: the ghostty engine keeps what
 * has yet to be drawn for a single reader, and each view sizes the terminal it has.
 *
 * A surface counts as hidden until [setVisible] says otherwise. A hidden one isn't drawn, as drawing can scroll it: it
 * catches up once it's visible.
 */
class TerminalSurfaces {
    private class Live {
        var visible = false
        var stale = false
    }

    private val live = LinkedHashMap<TerminalSurface, Live>()

    /** Shows [model] in [surface], taking it from the surface that has it. */
    fun attach(surface: TerminalSurface, model: TerminalModel) {
        if (surface.model === model) return
        live.keys.filter { it.model === model }.forEach(::detach)
        live.getOrPut(surface, ::Live)
        surface.attach(model)
    }

    /** Takes [surface]'s model from it; nothing for one that has none. */
    fun detach(surface: TerminalSurface) {
        if (live.remove(surface) != null) surface.detach()
    }

    /** Whether [surface], which has a model, is on screen. */
    fun setVisible(surface: TerminalSurface, on: Boolean) {
        val l = live[surface] ?: return
        l.visible = on
        if (on && l.stale) draw(surface, l)
    }

    /** The surface [model] is on screen in, or null. */
    fun surfaceOf(model: TerminalModel): TerminalSurface? = live.entries.firstOrNull { (s, l) -> l.visible && s.model === model }?.key

    /** Draws [model] anew where it's on screen, or once it is. */
    fun redraw(model: TerminalModel) {
        val (surface, l) = live.entries.firstOrNull { it.key.model === model } ?: return
        l.stale = true
        if (l.visible) draw(surface, l)
    }

    /** [model] changed while the screen doesn't show: [redrawStale] or a [redraw] draws it. */
    fun markStale(model: TerminalModel) {
        live.entries.firstOrNull { it.key.model === model }?.value?.stale = true
    }

    /** Draws what is on screen and changed since it was drawn. */
    fun redrawStale() {
        for ((s, l) in live) if (l.visible && l.stale) draw(s, l)
    }

    /** Repaints every surface: the colours changed, not the text. */
    fun invalidate() = live.keys.forEach { it.view.invalidate() }

    private fun draw(surface: TerminalSurface, l: Live) {
        l.stale = false
        surface.screenChanged()
    }
}
