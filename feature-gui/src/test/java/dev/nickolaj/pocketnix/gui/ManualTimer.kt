package dev.nickolaj.pocketnix.gui

/** A delay that runs only when the test says time passed. */
internal class ManualTimer : Timer {
    private val due = LinkedHashMap<Runnable, Long>()
    var now = 0L

    override fun schedule(delayMs: Long, r: Runnable) {
        due[r] = now + delayMs
    }

    override fun cancel(r: Runnable) {
        due.remove(r)
    }

    fun advance(ms: Long) {
        now += ms
        for ((r, at) in due.entries.toList()) {
            if (at <= now) {
                due.remove(r)
                r.run()
            }
        }
    }
}
