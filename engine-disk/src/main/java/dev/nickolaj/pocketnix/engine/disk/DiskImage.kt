package dev.nickolaj.pocketnix.engine.disk

import android.annotation.SuppressLint
import android.content.Context
import android.os.StatFs
import android.system.Os
import android.util.Log
import dev.nickolaj.pocketnix.core.Requirement
import java.io.File
import java.io.RandomAccessFile

/** The guest's disk: one raw GPT image in app-private storage (virtmgr can't open FUSE paths). */
object DiskImage {
    internal const val DISK = "disk.img"

    /** [hasBalloon]'s mark. */
    internal const val BALLOON = "disk.balloon"

    fun file(context: Context): File = File(context.filesDir, DISK)

    /** [Requirement.id] of [requirement]. */
    const val REQUIREMENT = "disk.image"

    /** An engine that boots this disk needs it to exist. */
    fun requirement(context: Context) = Requirement(REQUIREMENT, file(context).exists(), "Set up a disk image in pocketnix, or run on a computer: pocketnix provision --image …", "A NixOS disk")

    /**
     * The disk's size: all of the storage it's on, in whole MiB. The file is
     * sparse, and the agent's storage balloon (HostState.storageAvailable)
     * keeps the guest from filling more of it than the phone has free.
     */
    fun size(context: Context): Long = context.filesDir.totalSpace and MIB_MASK

    /** What the disk takes of the phone's storage: the sparse file's allocated blocks, in bytes. */
    fun allocated(context: Context): Long = runCatching { Os.stat(file(context).path).st_blocks * 512 }.getOrDefault(0L)

    /** The phone's free space for a new disk, in whole GB. */
    @SuppressLint("UsableSpace")
    fun freeGb(context: Context): Int = (context.filesDir.usableSpace shr 30).toInt()

    /**
     * Deletes the `.part` files a provision or a setup left when it stopped
     * halfway: unwritten for [STALE_PART_MS], as one under way writes all
     * along. The provider may be mid-provision when this runs. A finished
     * [Checkpoint] isn't a part, whatever its age.
     */
    fun sweepParts(context: Context) {
        val now = System.currentTimeMillis()
        context.filesDir.listFiles { f -> f.name.endsWith(".part") && now - f.lastModified() > STALE_PART_MS }?.forEach {
            Log.i(TAG, "deleting the unfinished ${it.name}")
            it.delete()
        }
    }

    /** A new disk is being sent to the phone, as far as its `.part` tells: the last of it came a short while ago. */
    fun arriving(context: Context): Boolean = System.currentTimeMillis() - File(context.filesDir, "$DISK.part").lastModified() < ARRIVING_MS

    private const val STALE_PART_MS = 60 * 60_000L

    /** The hash before a commit writes nothing for minutes. */
    private const val ARRIVING_MS = 10 * 60_000L
    private const val TAG = "DiskImage"

    /**
     * Grows [file] for its next boot, when the guest grows its root partition into it; never shrinks.
     * [balloon]: the guest's agent caps its free space at the phone's (see [growTo]).
     * [reserve]: bytes a disk without one must leave the phone.
     */
    fun grow(context: Context, file: File, balloon: Boolean, reserve: Long) {
        val allocated = runCatching { Os.stat(file.path).st_blocks * 512 }.getOrDefault(0L)
        val free = runCatching { StatFs(context.filesDir.path).availableBytes }.getOrDefault(0L)
        val want = growTo(size(context), allocated, free, balloon, reserve)
        if (file.length() < want) RandomAccessFile(file, "rw").use { it.setLength(want) }
    }

    /**
     * The size to grow a disk of [allocated] bytes to: [size] under a [balloon], else only what leaves
     * the guest the phone's [free] space less [reserve], as nothing else caps it.
     */
    fun growTo(size: Long, allocated: Long, free: Long, balloon: Boolean, reserve: Long): Long = if (balloon) {
        size
    } else {
        minOf(size, (allocated + free - reserve).coerceAtLeast(0) and MIB_MASK)
    }

    /** Records whether the agent on the disk caps the guest's free space, for the next launch's [grow]. */
    fun setBalloon(context: Context, balloon: Boolean) {
        val mark = balloonMark(context)
        if (!balloon) {
            mark.delete()
            return
        }
        val id = Os.stat(file(context).path).st_ino.toString()
        if (runCatching { mark.readText() }.getOrNull() != id) mark.writeText(id)
    }

    /** Whether this disk's agent caps the guest's free space: the mark names the disk's inode, which a replaced disk doesn't keep. */
    fun hasBalloon(context: Context): Boolean = runCatching { balloonMark(context).readText() == Os.stat(file(context).path).st_ino.toString() }.getOrDefault(false)

    private fun balloonMark(context: Context) = File(context.filesDir, BALLOON)

    private const val MIB_MASK = ((1L shl 20) - 1).inv()
}
