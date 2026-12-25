package dev.nickolaj.pocketnix.gui

/** Hands [apply] a [value] once it has stood for [delayMs], and nothing for one that comes back to what it was. Main thread only. */
internal class Settled<T>(private var value: T, private val delayMs: Long, private val timer: Timer, private val apply: (T) -> Unit) {
    private var next = value
    private val settle = Runnable {
        if (next != value) {
            value = next
            apply(next)
        }
    }

    fun told(v: T) {
        if (v == next) return
        next = v
        timer.schedule(delayMs, settle)
    }
}
