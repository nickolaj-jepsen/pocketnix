package dev.nickolaj.pocketnix.provision

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import dev.nickolaj.pocketnix.BuildConfig
import dev.nickolaj.pocketnix.PocketnixApp
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.avf.AvfEngine
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.engine.disk.DiskLock
import dev.nickolaj.pocketnix.exemptHiddenApis
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile

/**
 * `pocketnix provision`'s way into app-private storage, for the adb shell
 * user only (`content call` / `content write`), so it works for release
 * builds, where `run-as` doesn't. The image is written to a part file:
 *
 * - call `status`: disk=<bool>, running=<bool> (the local VM runs on the disk,
 *   maybe behind another active guest: [diskTaken])
 * - call `begin`, arg <bytes>: a fresh sparse part file of that size
 * - write `content://<authority>/disk?offset=<n>`: bytes at that offset
 * - call `commit`, arg `replace` to overwrite: the part file becomes the disk
 *
 * and `pocketnix doctor` asks what this phone's AVF offers the app:
 *
 * - call `caps`: [capsAnswer]'s pairs, found by reflection alone, without
 *   building a VM config or connecting to virtmgr
 *
 * Errors come back as an `error` key rather than exceptions, which `content`
 * would only print as a stack trace.
 */
class ProvisionProvider : ContentProvider() {
    override fun onCreate() = true

    private val disk: File get() = DiskImage.file(context!!)
    private val image: ProvisionedImage get() = ProvisionedImage(disk) { diskTaken(context!!, (context!!.applicationContext as PocketnixApp).vm.active.local) }

    private fun caps(): Caps {
        val ctx = context!!
        val vm = (ctx.applicationContext as PocketnixApp).vm
        // This call can beat PocketnixApp.onCreate's exemption.
        exemptHiddenApis()
        val phone = AvfEngine.inspectPhone(ctx)
        return Caps(
            capabilities = phone.capabilities,
            manager = phone.manager,
            gpuFlagTypes = phone.gpuFlagTypes,
            rawConfigBinder = phone.rawConfigBinder,
            autoMemoryBalloon = phone.autoMemoryBalloon,
            launched = vm.active.local.launched,
            appVersion = BuildConfig.VERSION_NAME,
            memoryMb = vm.active.forLocal.memoryMb
        )
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        requireAdbCaller("provision")
        val out = Bundle()
        try {
            when (method) {
                "status" -> {
                    out.putBoolean("disk", disk.exists())
                    out.putBoolean("running", image.running())
                }

                "begin" -> image.begin(arg)

                "commit" -> {
                    image.commit(replace = arg == "replace", sha256 = extras?.getString("sha256"))
                    (context!!.applicationContext as PocketnixApp).vm.active.forLocal.forgetConfig()
                }

                "caps" -> for ((k, v) in capsAnswer(caps())) out.putString(k, v)

                else -> error("unknown method $method")
            }
            out.putBoolean("ok", true)
        } catch (e: Exception) {
            out.putString("error", e.message ?: e.javaClass.simpleName)
        }
        return out
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        requireAdbCaller("provision")
        if (uri.path != "/disk") throw FileNotFoundException(uri.toString())
        val part = image.partToWrite()
        val offset = uri.getQueryParameter("offset")?.toLongOrNull() ?: 0L
        // No truncation: chunks land at their offsets in the pre-sized part file.
        val pfd = ParcelFileDescriptor.open(part, ParcelFileDescriptor.MODE_WRITE_ONLY)
        // The receiving side shares this file description, offset included.
        Os.lseek(pfd.fileDescriptor, offset, OsConstants.SEEK_SET)
        return pfd
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

/**
 * The image [disk] and the part file it comes from. Nothing here touches
 * either while [running], whose guest is on [disk]: writes under a running VM
 * corrupt its disk.
 *
 * @throws IllegalStateException from a step refused, with why as its message
 */
internal class ProvisionedImage(private val disk: File, val running: () -> Boolean) {
    private val part = File(disk.path + ".part")

    private fun refuseWhileRunning() {
        if (running()) error("the VM is running")
    }

    /** A fresh sparse part file of [size] bytes, given as text. */
    fun begin(size: String?) {
        refuseWhileRunning()
        val bytes = size?.toLongOrNull() ?: error("begin needs the image size")
        part.delete()
        RandomAccessFile(part, "rw").use { it.setLength(bytes) }
    }

    /** The part file, to write chunks to. @throws FileNotFoundException without a [begin] */
    fun partToWrite(): File {
        refuseWhileRunning()
        if (!part.exists()) throw FileNotFoundException("call begin first")
        return part
    }

    /** The part file becomes the disk, an existing one only with [replace], and only if it hashes to [sha256] where that's given. */
    fun commit(replace: Boolean, sha256: String?) {
        refuseWhileRunning()
        if (!part.exists()) error("nothing to commit; call begin first")
        if (disk.exists() && !replace) error("a disk image exists; commit with replace to destroy it")
        // A write that failed on the phone (a full /data) may not have reached provision.
        sha256?.let { want ->
            val got = sha256(part)
            if (got != want) error("the image on the phone doesn't match what was sent (sha256 $got); provision again")
        }
        if (!part.renameTo(disk)) error("couldn't move the image into place")
    }
}

/**
 * Whether [engine] runs a guest on the disk image, which provision must then
 * leave alone; an engine without a local disk never does.
 */
fun diskInUse(engine: VmEngine): Boolean = engine.capabilities.localDisk && engine.state.value.up()

/** [diskInUse], or another process of the app has the disk, whatever [engine] knows of it. */
internal fun diskTaken(context: Context, engine: VmEngine): Boolean = diskInUse(engine) || DiskLock.heldElsewhere(context) != null

/** Throws unless the binder call in progress comes from the adb shell (or root); [what] names the refused action. */
fun requireAdbCaller(what: String) {
    val uid = Binder.getCallingUid()
    if (uid != Process.SHELL_UID && uid != Process.ROOT_UID) throw SecurityException("only adb may $what")
}

private fun sha256(f: File): String {
    val md = java.security.MessageDigest.getInstance("SHA-256")
    f.inputStream().use { input ->
        val buf = ByteArray(1 shl 20)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}
