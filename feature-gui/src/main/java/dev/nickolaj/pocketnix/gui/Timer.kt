package dev.nickolaj.pocketnix.gui

import android.os.Handler
import android.os.Looper
import dev.nickolaj.pocketnix.core.guard

/** Delayed work on the main thread: the main looper's, or a test's clock. */
internal interface Timer {
    /** Runs [r] in [delayMs], and not when an earlier call said. */
    fun schedule(delayMs: Long, r: Runnable)

    fun cancel(r: Runnable)
}

/** The main looper's [Timer]; what the work throws is logged under [what]. */
internal class MainTimer(private val what: String) : Timer {
    private val main = Handler(Looper.getMainLooper())
    private val waiting = HashMap<Runnable, Runnable>()

    override fun schedule(delayMs: Long, r: Runnable) {
        val guarded = Runnable {
            waiting.remove(r)
            guard(what) { r.run() }
        }
        waiting.put(r, guarded)?.let(main::removeCallbacks)
        main.postDelayed(guarded, delayMs)
    }

    override fun cancel(r: Runnable) {
        waiting.remove(r)?.let(main::removeCallbacks)
    }

    fun cancelAll() {
        waiting.values.forEach(main::removeCallbacks)
        waiting.clear()
    }
}
