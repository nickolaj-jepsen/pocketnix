package dev.nickolaj.pocketnix.terminal

/**
 * What a tab has cost the main thread since its model began, measured the same
 * way on every engine. Written on the main thread; readable from any.
 *
 * An append is one batch of guest output entering the emulator: parsing it, changing
 * the screen, and any listener calls that makes. Its time leaves out the wait for
 * output and the queue in front of it. A draw is one `onDraw` of the surface showing
 * the model: reading what to draw and recording it, not rasterising, which is
 * `RenderThread`'s. A tab that isn't on screen appends and doesn't draw.
 */
class TerminalCounters {
    @Volatile var bytesAppended = 0L
        private set

    @Volatile var appends = 0L
        private set

    @Volatile var appendNs = 0L
        private set

    /** `System.nanoTime` at the last append's end, 0 before the first. */
    @Volatile var lastAppendAtNs = 0L
        private set

    @Volatile var draws = 0L
        private set

    @Volatile var drawNs = 0L
        private set

    /** One append of [bytes] of guest output, between two `System.nanoTime`s. */
    fun appended(bytes: Int, startNs: Long, endNs: Long) {
        bytesAppended += bytes
        appends++
        appendNs += endNs - startNs
        lastAppendAtNs = endNs
    }

    /** One draw, from a `System.nanoTime` to now. */
    fun drew(startNs: Long) {
        draws++
        drawNs += System.nanoTime() - startNs
    }
}
