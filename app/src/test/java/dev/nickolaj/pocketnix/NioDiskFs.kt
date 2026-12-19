package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.engine.disk.DiskFs
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/** [DiskFs] on real files without Android, with the phone's free space as told. Durability is taken for granted. */
internal class NioDiskFs : DiskFs {
    @Volatile var space = 100L shl 30

    /** Called before each change, by [DiskFs]'s name for it and the file where it has one; throws to fail it. */
    @Volatile var before: (String, File?) -> Unit = { _, _ -> }

    override fun inode(file: File): Long? = if (file.exists()) Files.getAttribute(file.toPath(), "unix:ino") as Long else null

    override fun modified(file: File): Long? = if (file.exists()) Files.getLastModifiedTime(file.toPath()).to(TimeUnit.NANOSECONDS) else null

    override fun allocated(file: File): Long? = if (file.exists()) file.length() else null

    override fun free() = space

    /** The file is all data. */
    override fun dataRange(fd: FileDescriptor, from: Long): LongRange? = FileInputStream(fd).channel.size().let { size -> if (from < size) from until size else null }

    override fun create(file: File): RandomAccessFile {
        before("create", file)
        return RandomAccessFile(file, "rw").apply { setLength(0) }
    }

    override fun write(to: RandomAccessFile, at: Long, bytes: ByteArray, count: Int) {
        before("write", null)
        to.seek(at)
        to.write(bytes, 0, count)
    }

    override fun setLength(to: RandomAccessFile, length: Long) = to.setLength(length)

    override fun sync(fd: FileDescriptor) = before("sync", null)

    override fun syncDir() = before("syncDir", null)

    override fun rename(from: File, to: File) {
        before("rename", from)
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    override fun delete(file: File) {
        before("delete", file)
        if (file.exists() && !file.delete()) throw IOException("couldn't delete $file")
    }
}
