package dev.nickolaj.pocketnix.engine.disk

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/** Someone else has the guest's disk, in this process or another. */
class DiskBusy internal constructor(holder: String) : IOException("The guest's disk is in use${if (holder.isEmpty()) "" else " ($holder)"}. Try again shortly, or restart the app if this keeps happening.")

/** One holder's claim on the guest's disk. Both calls may block, on files and on another process. */
interface DiskClaim {
    /**
     * Takes the disk, or keeps it.
     *
     * @throws DiskBusy while another holder has it
     * @throws IOException for a lock file that can't be used: no other process can see the claim then, but it counts in this one
     */
    fun take()

    /** Gives the disk up. Nothing while this claim doesn't have it. */
    fun letGo()

    /** Nothing to keep anyone else from. */
    object None : DiskClaim {
        override fun take() = Unit

        override fun letGo() = Unit
    }
}

/**
 * Who may touch [DiskImage]'s file: one holder at a time, in this process or another of the app's. The kernel's lock on
 * [FILE] says so across processes and goes with the process that has it; the file's text names the holder.
 *
 * Nothing else may open [FILE]: closing any descriptor of it drops this process's lock (POSIX record locks), so while this
 * process holds it every answer here comes from memory.
 */
object DiskLock {
    private const val TAG = "DiskLock"
    private const val FILE = "disk.lock"

    /** How long [take] tries, as another process's [heldElsewhere] holds the lock for an instant. */
    private const val TAKE_MS = 1_000L

    /** How often a holder that hasn't written its name yet is asked again. */
    private const val NAME_TRIES = 5
    private const val POLL_MS = 10L

    /** A holder in this process. [lock] is open while the kernel's lock is held, null where the file couldn't be used. */
    private class Held(val holder: String) {
        var lock: RandomAccessFile? = null
    }

    /** By the lock file's path. Guarded, as every use of the file is, by this object's monitor. */
    private val held = HashMap<String, Held>()

    /** [holder]'s claim, which touches nothing until it's taken. */
    fun claim(context: Context, holder: String): DiskClaim = object : DiskClaim {
        override fun take() = take(context, holder)

        override fun letGo() = letGo(context, holder)
    }

    /** [DiskClaim.take] for [holder], which may have the disk already. */
    fun take(context: Context, holder: String) {
        val file = file(context)
        val giveUpAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TAKE_MS)
        while (!tryTake(file, holder)) {
            if (System.nanoTime() > giveUpAt) throw DiskBusy(heldElsewhere(context).orEmpty())
            Thread.sleep(POLL_MS)
        }
    }

    /** False while another process has the lock. */
    @Synchronized
    private fun tryTake(file: File, holder: String): Boolean {
        val mine = held[file.path] ?: Held(holder)
        if (mine.holder != holder) throw DiskBusy(mine.holder)
        if (mine.lock != null) return true
        val open = try {
            lockedOrNull(file) ?: return false
        } catch (e: IOException) {
            held[file.path] = mine
            throw e
        }
        mine.lock = open
        held[file.path] = mine
        open.setLength(0)
        open.write(holder.toByteArray())
        return true
    }

    private fun lockedOrNull(file: File): RandomAccessFile? {
        val open = RandomAccessFile(file, "rw")
        var locked = false
        try {
            locked = open.channel.tryLock() != null
        } finally {
            if (!locked) open.close()
        }
        return open.takeIf { locked }
    }

    /** [DiskClaim.letGo] for [holder]. */
    @Synchronized
    fun letGo(context: Context, holder: String) {
        val file = file(context)
        if (held[file.path]?.holder != holder) return
        val lock = held.remove(file.path)?.lock ?: return
        try {
            // So that nobody reads this name between the next holder's lock and its own.
            lock.setLength(0)
        } catch (e: IOException) {
            Log.w(TAG, "emptying $FILE: $e")
        } finally {
            lock.close()
        }
    }

    /** Whether this process has the disk, for any holder. Never touches the file. */
    fun heldHere(context: Context): Boolean = file(context).path.let { path -> synchronized(this) { path in held } }

    /**
     * Another process's holder, as it named itself, else null: also while this process has the disk. Empty for one that can't
     * be told, where there may be none.
     */
    fun heldElsewhere(context: Context): String? {
        val file = file(context)
        repeat(NAME_TRIES) {
            val holder = peek(file)
            if (holder == null || holder.isNotEmpty()) return holder
            Thread.sleep(POLL_MS)
        }
        return ""
    }

    @Synchronized
    private fun peek(file: File): String? {
        if (file.path in held || !file.exists()) return null
        return try {
            RandomAccessFile(file, "r").use {
                // Shared, so that two who ask at once don't take each other for a holder.
                if (it.channel.tryLock(0, Long.MAX_VALUE, true) != null) null else it.readLine().orEmpty()
            }
        } catch (e: IOException) {
            Log.w(TAG, "reading $FILE: $e")
            ""
        }
    }

    private fun file(context: Context): File = File(context.filesDir, FILE).let { f -> runCatching { f.canonicalFile }.getOrDefault(f.absoluteFile) }
}
