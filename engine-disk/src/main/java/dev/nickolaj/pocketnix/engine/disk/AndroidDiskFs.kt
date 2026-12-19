package dev.nickolaj.pocketnix.engine.disk

import android.os.StatFs
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/** The phone's [DiskFs], for files in [dir]. */
class AndroidDiskFs(private val dir: File) : DiskFs {
    override fun inode(file: File): Long? = stat(file)?.st_ino

    override fun modified(file: File): Long? = stat(file)?.st_mtim?.let { TimeUnit.SECONDS.toNanos(it.tv_sec) + it.tv_nsec }

    override fun allocated(file: File): Long? = stat(file)?.let { it.st_blocks * STAT_BLOCK }

    override fun free(): Long = try {
        StatFs(dir.path).availableBytes
    } catch (e: IllegalArgumentException) {
        throw IOException("${dir.path}: ${e.message}", e)
    }

    override fun dataRange(fd: FileDescriptor, from: Long): LongRange? {
        // ENXIO: nothing but a hole up to the end, or past it.
        val start = orNull(OsConstants.ENXIO) { Os.lseek(fd, from, SEEK_DATA) } ?: return null
        return start until checked { Os.lseek(fd, start, SEEK_HOLE) }
    }

    override fun create(file: File): RandomAccessFile {
        val open = RandomAccessFile(file, "rw")
        try {
            open.setLength(0)
        } catch (e: IOException) {
            open.close()
            throw e
        }
        return open
    }

    override fun write(to: RandomAccessFile, at: Long, bytes: ByteArray, count: Int) {
        to.seek(at)
        to.write(bytes, 0, count)
    }

    override fun setLength(to: RandomAccessFile, length: Long) = to.setLength(length)

    override fun sync(fd: FileDescriptor) = checked { Os.fsync(fd) }

    override fun syncDir() = checked {
        val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    }

    override fun rename(from: File, to: File) = checked { Os.rename(from.path, to.path) }

    override fun delete(file: File) {
        orNull(OsConstants.ENOENT) { Os.remove(file.path) }
    }

    private fun stat(file: File): StructStat? = orNull(OsConstants.ENOENT) { Os.stat(file.path) }

    private fun <T> checked(call: () -> T): T = try {
        call()
    } catch (e: ErrnoException) {
        throw IOException(e.message, e)
    }

    /** [call]'s answer, or null where it fails with [errno]. */
    private fun <T> orNull(errno: Int, call: () -> T): T? = try {
        call()
    } catch (e: ErrnoException) {
        if (e.errno != errno) throw IOException(e.message, e)
        null
    }

    private companion object {
        // Linux's lseek(2), which OsConstants leaves out.
        const val SEEK_DATA = 3
        const val SEEK_HOLE = 4

        /** The unit of `st_blocks`, whatever the file system's own. */
        const val STAT_BLOCK = 512L
    }
}
