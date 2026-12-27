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

    /** Runs what falls due, each at its time, and what that schedules in turn. */
    fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val (r, at) = due.entries.filter { it.value <= end }.minByOrNull { it.value } ?: break
            due.remove(r)
            now = maxOf(now, at)
            r.run()
        }
        now = end
    }
}
