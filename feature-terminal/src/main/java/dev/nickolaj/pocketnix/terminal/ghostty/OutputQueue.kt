package dev.nickolaj.pocketnix.terminal.ghostty

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Bytes from a backend's thread to the main thread: at most [capacity] wait, and a writer past that blocks. */
internal class OutputQueue(private val capacity: Int) {
    private val bytes = ByteArray(capacity)
    private val lock = ReentrantLock()
    private val hasRoom = lock.newCondition()
    private var head = 0
    private var stored = 0
    private var open = true

    /**
     * Blocks until all of [count] from [offset] are queued, calling [queued]
     * whenever some are; false if [close] came first, or the thread was interrupted.
     */
    fun write(data: ByteArray, offset: Int, count: Int, queued: () -> Unit): Boolean {
        var from = offset
        var left = count
        while (left > 0) {
            lock.withLock {
                try {
                    while (open && stored == capacity) hasRoom.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
                if (!open) return false
                val tail = (head + stored) % capacity
                val n = minOf(left, capacity - stored, capacity - tail)
                data.copyInto(bytes, tail, from, from + n)
                stored += n
                from += n
                left -= n
            }
            queued()
        }
        return true
    }

    /** Moves what's queued into [into] without blocking, also after [close]; the number of bytes. */
    fun read(into: ByteArray): Int = lock.withLock {
        var total = 0
        while (stored > 0 && total < into.size) {
            val n = minOf(stored, into.size - total, capacity - head)
            bytes.copyInto(into, total, head, head + n)
            head = (head + n) % capacity
            stored -= n
            total += n
        }
        if (total > 0) hasRoom.signalAll()
        total
    }

    val isEmpty: Boolean get() = lock.withLock { stored == 0 }

    /** Accepts writes again, after a [close] whose output has been read. */
    fun reopen() = lock.withLock { open = true }

    /** Refuses writes from now on, and wakes those blocked. */
    fun close() = lock.withLock {
        open = false
        hasRoom.signalAll()
    }
}
