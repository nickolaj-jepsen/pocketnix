package dev.nickolaj.pocketnix.engine.disk

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import org.json.JSONException
import org.json.JSONObject

/**
 * One copy of the guest's disk beside it in [dir], to go back to. Whenever the process dies or the phone goes off, the disk
 * is a whole one and a file named [COPY] is a complete copy; [reconcile] and [sweepPart] clear up after it.
 *
 * Its [NOTE] holds what else goes back with the disk, and names the file it belongs to by inode, which a rename keeps.
 *
 * Everything here blocks, and one call at a time may change the files. Any of it throws an [IOException] where a file
 * operation fails.
 */
class Checkpoint(
    dir: File,
    private val fs: DiskFs,
    /** How much of a copy may wait in the page cache, which counts against the app's memory limit. */
    private val syncStep: Long = SYNC_STEP
) {
    private val disk = File(dir, DiskImage.DISK)
    private val balloon = File(dir, DiskImage.BALLOON)
    private val copy = File(dir, COPY)
    private val part = File(dir, PART)
    private val note = File(dir, NOTE)
    private val noteTmp = File(dir, "$NOTE.tmp")

    /** When the copy was made, in ms since the epoch, and the bytes it takes of the phone. */
    data class Taken(val at: Long, val allocated: Long)

    /** [managed]: what `take` was given. */
    private class Note(val inode: Long, val managed: JSONObject?)

    fun taken(): Taken? {
        val at = fs.modified(copy) ?: return null
        return Taken(TimeUnit.NANOSECONDS.toMillis(at), fs.allocated(copy) ?: return null)
    }

    /** The free space [take] wants, in bytes: the copy's, [GUEST_ROOM], and the [reserve] left for the phone. */
    fun needed(reserve: Long): Long = (fs.allocated(disk) ?: 0L) + reserve + GUEST_ROOM

    /** The bytes the app may still write, to hold against [needed]. */
    fun free(): Long = fs.free()

    /**
     * Copies the disk, which nothing may write meanwhile: the caller holds [DiskLock]. False when [stop], asked all along,
     * ended it. Then, as when it throws, there is no checkpoint. The exception: one that couldn't be made durable is
     * reported as a failure and stays, as [taken] says. Refused while [reconcile] still has a [discard] to finish.
     *
     * [managed] comes back with the disk, through [discard]. Free space under [reserve] ends the copy. [progress] gets the
     * bytes read, at most `total`, after each [BUFFER].
     */
    fun take(managed: JSONObject?, reserve: Long, stop: () -> Boolean, progress: (done: Long, total: Long) -> Unit): Boolean {
        if (fs.inode(copy) != null) throw IOException("There is a checkpoint already. Restore or delete it first.")
        if (fs.inode(disk) == null) throw IOException("There is no disk to copy.")
        // Its note goes in clear(), and with it the only copy of what is still to be restored.
        if (unfinished() != null) throw IOException("Going back to the last checkpoint isn't finished. Restart the app first.")
        clear()
        if (fs.free() < needed(reserve)) throw noRoom()
        val whole = try {
            copyDisk(reserve, stop, progress).also { if (it) name(managed) }
        } catch (t: Throwable) {
            try {
                clear()
            } catch (e: IOException) {
                t.addSuppressed(e)
            }
            throw t
        }
        if (whole) fs.syncDir() else clear()
        return whole
    }

    /**
     * The checkpoint becomes the disk, and [restore] gets what [take] was given with it.
     *
     * After a throw that leaves a checkpoint ([taken]), the disk is as it was. After any other it's the checkpoint's, and
     * what [restore] does may be missing: the guest mustn't start until [reconcile] has run it.
     */
    fun discard(restore: (JSONObject) -> Unit) {
        if (fs.inode(copy) == null) throw IOException("There is no checkpoint to go back to.")
        // It may name an inode number that's used again.
        fs.delete(balloon)
        fs.rename(copy, disk)
        fs.syncDir()
        reconcile(restore)
    }

    /** Deletes the checkpoint; the disk stays as it is. */
    fun keep() {
        if (fs.inode(copy) == null) throw IOException("There is no checkpoint to delete.")
        // A kill mustn't leave a usable checkpoint without its choices. Keep its inode until the note is gone.
        fs.rename(copy, part)
        fs.syncDir()
        clear()
        fs.syncDir()
    }

    /**
     * Finishes a [discard] cut short, and deletes what belongs to no checkpoint, except the part of a copy ([sweepPart]).
     * Quick, unless [restore] isn't. What [restore] throws comes out, and the next call runs it again.
     */
    fun reconcile(restore: (JSONObject) -> Unit) {
        fs.delete(noteTmp)
        if (fs.inode(note) == null) return
        val copyInode = fs.inode(copy)
        if (copyInode != null) {
            if (readNote()?.inode != copyInode) fs.delete(note)
            return
        }
        unfinished()?.let {
            // A power cut that undid the rename, which a kill may have left to this, would leave the newer disk with the old choices.
            fs.syncDir()
            it.managed?.let(restore)
        }
        fs.delete(note)
        // Or a power cut brings the note back, and the next start restores over newer choices.
        fs.syncDir()
    }

    /**
     * Deletes the part of a copy that a dead process left; many GiB, so it takes a while. Only after [reconcile], whose
     * note may name the part's inode, and never beside a [take].
     */
    fun sweepPart() = fs.delete(part)

    /** Removes an unnamed copy. Its note goes first, before another file can get its inode number. */
    private fun clear() {
        fs.delete(noteTmp)
        fs.delete(note)
        fs.delete(part)
    }

    /** The disk into [part], whole and durable. False when [stop] ended it. */
    private fun copyDisk(reserve: Long, stop: () -> Boolean, progress: (done: Long, total: Long) -> Unit): Boolean {
        val modified = fs.modified(disk)
        val total = fs.allocated(disk) ?: 0L
        RandomAccessFile(disk, "r").use { from ->
            // A file system may call a range a hole while its data is only in the page cache.
            fs.sync(from.fd)
            val length = from.length()
            fs.create(part).use { to ->
                fun flush() {
                    fs.sync(to.fd)
                    if (fs.free() < reserve) throw noRoom()
                }
                val buf = ByteArray(BUFFER)
                var at = 0L
                var done = 0L
                var unsynced = 0L
                while (at < length) {
                    val data = fs.dataRange(from.fd, at) ?: break
                    at = data.first
                    while (at <= data.last) {
                        if (stop()) return false
                        from.seek(at)
                        val n = from.read(buf, 0, minOf(buf.size.toLong(), data.last - at + 1).toInt())
                        if (n < 0) throw written()
                        // Unwritten stays a hole: ext4's zeroed inode tables take over a GiB of the phone otherwise.
                        if (!buf.allZero(n)) {
                            fs.write(to, at, buf, n)
                            unsynced += n
                        }
                        at += n
                        done += n
                        if (unsynced >= syncStep) {
                            flush()
                            unsynced = 0
                        }
                        progress(minOf(done, total), total)
                    }
                }
                fs.setLength(to, length)
                flush()
            }
        }
        if (fs.modified(disk) != modified) throw written()
        return !stop()
    }

    /** Makes the whole [part] the checkpoint, with its note. */
    private fun name(managed: JSONObject?) {
        val inode = fs.inode(part) ?: throw IOException("The copy is gone.")
        val text = JSONObject().put("inode", inode).put("managed", managed ?: JSONObject.NULL).toString().toByteArray()
        fs.create(noteTmp).use {
            fs.write(it, 0, text, text.size)
            fs.sync(it.fd)
        }
        fs.rename(noteTmp, note)
        // So that no checkpoint comes out of a power cut without its note.
        fs.syncDir()
        fs.rename(part, copy)
    }

    /** The note of a [discard] whose disk is in place and whose [restore][reconcile] isn't known to have run, else null. */
    private fun unfinished(): Note? = if (fs.inode(note) == null) null else readNote()?.takeIf { it.inode == fs.inode(disk) }

    private fun readNote(): Note? {
        val text = note.readText()
        return try {
            JSONObject(text).let { Note(it.getLong("inode"), it.optJSONObject("managed")) }
        } catch (_: JSONException) {
            null
        }
    }

    private fun noRoom() = IOException("The phone has too little free space for a checkpoint.")

    private fun written() = IOException("Something wrote to the VM's disk while it was copied. Try again shortly.")

    private fun ByteArray.allZero(count: Int): Boolean {
        for (i in 0 until count) if (this[i].toInt() != 0) return false
        return true
    }

    companion object {
        /** Complete wherever it has this name. Not a `.part`, which [DiskImage.sweepParts] deletes. */
        private const val COPY = "disk.checkpoint"
        private const val PART = "$COPY.part"
        private const val NOTE = "$COPY.json"

        /** Left free beside a fresh copy: what the guest writes from then on takes space of its own. */
        const val GUEST_ROOM = 2L shl 30

        private const val BUFFER = 1 shl 20
        private const val SYNC_STEP = 256L shl 20
    }
}
