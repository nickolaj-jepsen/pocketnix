package dev.nickolaj.pocketnix.engine.disk

import android.util.Log
import dev.nickolaj.pocketnix.engine.ConsoleLog
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Lines the app itself writes on a console. [ConsoleLog.append] may wait on a slow tab, which it intends for the VM's own
 * output and which mustn't hold up lifecycle work. So a line goes on a thread of its own, in order, and its caller waits
 * only [WAIT_MS], which keeps it in its place among the VM's output unless a tab is behind.
 */
internal class ConsoleNotes(private val tag: String) {
    private class Note(val console: ConsoleLog, val line: String) {
        val written = CountDownLatch(1)
    }

    private val queue = ArrayDeque<Note>()
    private var writing = false

    /** Writes [line] on [console], returning once it's written or [WAIT_MS] has passed. Past [MAX_WAITING], it's dropped. */
    fun say(console: ConsoleLog, line: String) {
        val note = Note(console, line)
        synchronized(queue) {
            if (queue.size >= MAX_WAITING) {
                Log.w(tag, "a tab is behind, so a console line is dropped: $line")
                return
            }
            queue.add(note)
            if (!writing) {
                try {
                    Thread(::write, "$tag-console-notes").apply { isDaemon = true }.start()
                    writing = true
                } catch (e: Throwable) {
                    queue.remove(note)
                    Log.w(tag, "no thread for a console line: $e")
                    return
                }
            }
        }
        try {
            note.written.await(WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun write() {
        while (true) {
            val note = synchronized(queue) {
                queue.poll() ?: run {
                    writing = false
                    null
                }
            } ?: return
            try {
                note.console.append(note.line)
            } catch (e: Throwable) {
                Log.w(tag, "a console line: $e")
            }
            note.written.countDown()
        }
    }

    private companion object {
        const val WAIT_MS = 100L
        const val MAX_WAITING = 16
    }
}
