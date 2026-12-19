package dev.nickolaj.pocketnix.engine.disk

import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.RandomAccessFile

/**
 * What [Checkpoint] asks of and does to the files of one directory: every change goes through here, so that a test can end
 * the process at each. An [IOException] says a call failed.
 */
interface DiskFs {
    /** Null where there is no [file]. */
    fun inode(file: File): Long?

    /** When [file] was last written, in ns since the epoch; null where there is none. */
    fun modified(file: File): Long?

    /** The bytes [file] takes of the phone, which holes don't; null where there is none. */
    fun allocated(file: File): Long?

    /** The bytes the app may still write. */
    fun free(): Long

    /** The first range at or after [from] that isn't a hole; null once there is none. Moves [fd]'s position. */
    fun dataRange(fd: FileDescriptor, from: Long): LongRange?

    /** An empty [file] to write, new or emptied. */
    fun create(file: File): RandomAccessFile

    /** Writes the first [count] bytes of [bytes] at [at]. */
    fun write(to: RandomAccessFile, at: Long, bytes: ByteArray, count: Int)

    /** Cuts [to], or lengthens it by a hole. */
    fun setLength(to: RandomAccessFile, length: Long)

    /** Returns once the file's content would survive a power cut. */
    fun sync(fd: FileDescriptor)

    /** Returns once the directory's names would survive a power cut. */
    fun syncDir()

    /** In one step, also where it replaces a file. */
    fun rename(from: File, to: File)

    /** Nothing where there is no [file]. */
    fun delete(file: File)
}

/**
 * The finished image [part] becomes [disk], which a power cut leaves either as it was or whole. [check] may throw to stop it:
 * it runs right before the swap, as the sync of many GiB takes a while.
 */
fun DiskFs.putInPlace(part: File, disk: File, check: () -> Unit = {}) {
    RandomAccessFile(part, "rw").use { sync(it.fd) }
    check()
    rename(part, disk)
    syncDir()
}
