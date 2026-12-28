package dev.nickolaj.pocketnix.files

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import android.webkit.MimeTypeMap
import dev.nickolaj.pocketnix.agent.GuestFile
import dev.nickolaj.pocketnix.agent.GuestFiles
import dev.nickolaj.pocketnix.agent.RangedFile
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.R
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.featureHost
import dev.nickolaj.pocketnix.core.featureOf
import dev.nickolaj.pocketnix.core.guestLifecycle
import dev.nickolaj.pocketnix.core.mimeTypeOf
import java.io.File
import java.io.FileNotFoundException

/**
 * The guest's file-provider root (`pocketnix.guest.files.root`) in the Files
 * app and every file picker, read-write through the agent's file streams.
 * Each connected guest has a root of its own. With none connected the active
 * guest's is still listed, and says what to do.
 *
 * Document ids are "/" + the path under the root, after `@<guest>` for a
 * remote ([docId]): a grant an app kept names its guest's file, and fails while
 * that guest is away rather than reaching the same path on another.
 */
class GuestDocumentsProvider : DocumentsProvider() {
    // The copy fallback's close callbacks (the upload of a written file) run here.
    private val io by lazy { Handler(HandlerThread("guest-documents").apply { start() }.looper) }

    override fun onCreate(): Boolean {
        // Copies a previous process left: their descriptors died with it.
        documentsDir().deleteRecursively()
        return true
    }

    private val ctx: Context get() = context!!

    private fun documentsDir() = File(ctx.cacheDir, "documents")

    private fun filesOf(guest: String): GuestFiles? = ctx.featureHost.featureOf<FilesFeature>(guest)?.files()

    private fun record(guest: String): GuestRecord? = ctx.guestLifecycle.guests.value.find { it.id == guest }

    private fun away(guest: String): String = awayText(record(guest), unset = guest == ctx.featureHost.guest.value.id && ctx.guestLifecycle.status.value.unset)

    private fun filesFor(guest: String): GuestFiles = filesOf(guest) ?: throw FileNotFoundException(away(guest))

    /** Splits [docId] into its guest id and path under the root. */
    private fun split(docId: String): Pair<String, String> = splitDocId(docId) ?: throw IllegalArgumentException("bad document id $docId")

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val c = MatrixCursor(projection ?: ROOT_COLUMNS)
        val connected = ctx.featureHost.connectedGuests.filter { filesOf(it.id) != null }
        for (g in connected.ifEmpty { listOf(ctx.featureHost.guest.value) }) {
            val up = g in connected
            c.newRow().apply {
                add(Root.COLUMN_ROOT_ID, rootId(g.id))
                add(Root.COLUMN_DOCUMENT_ID, docId(g.id, ""))
                add(Root.COLUMN_TITLE, "${ctx.getString(R.string.app_name)}: ${g.name}")
                add(Root.COLUMN_SUMMARY, (if (up) GuestStatus(VmPhase.Running(null), boots = g is GuestRecord.Local) else ctx.guestLifecycle.status.value).short)
                add(Root.COLUMN_FLAGS, if (up) Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD else 0)
                add(Root.COLUMN_ICON, R.drawable.ic_pocketnix)
            }
        }
        c.setNotificationUri(ctx.contentResolver, DocumentsContract.buildRootsUri(authority(ctx)))
        return c
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val c = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        val (guest, path) = split(documentId)
        val f = filesOf(guest)
        when {
            f != null -> row(c, guest, call { f.stat(path) })

            // The root exists while stopped, so pickers can show why it's empty.
            path.isEmpty() && guest == ctx.featureHost.guest.value.id -> row(c, guest, GuestFile("", "", dir = true, size = 0, mtime = 0, writable = false))

            else -> throw FileNotFoundException(documentId)
        }
        return c
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val c = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        c.setNotificationUri(ctx.contentResolver, DocumentsContract.buildChildDocumentsUri(authority(ctx), parentDocumentId))
        val (guest, path) = split(parentDocumentId)
        val f = filesOf(guest)
        if (f == null) {
            c.extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, away(guest)) }
            return c
        }
        for (e in call { f.list(path) }.sortedWith(compareBy({ !it.dir }, { it.name.lowercase() }))) row(c, guest, e)
        return c
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val (guestId, p) = split(documentId)
        val f = filesFor(guestId)
        // A failed upload's copy stays this guest's, whoever is active when it closes.
        val guest = record(guestId) ?: throw FileNotFoundException(away(guestId))
        val ranged = call { f.openRanged(p, mode) } ?: return openCopy(f, guest, documentId, p, mode)
        // Its own thread: a slow guest read mustn't stall every other open file.
        val thread = HandlerThread("guest-document").apply { start() }
        // A proxy fd takes only these three; truncating and appending are RangedFile's.
        val pfdMode = when {
            mode == "r" -> ParcelFileDescriptor.MODE_READ_ONLY
            mode.contains('r') -> ParcelFileDescriptor.MODE_READ_WRITE
            else -> ParcelFileDescriptor.MODE_WRITE_ONLY
        }
        return try {
            ctx.getSystemService(StorageManager::class.java)
                .openProxyFileDescriptor(pfdMode, Ranged(ranged, guest, p, documentId, thread), Handler(thread.looper))
        } catch (e: Exception) {
            ranged.close()
            thread.quitSafely()
            throw FileNotFoundException(e.message).apply { initCause(e) }
        }
    }

    /**
     * A seekable descriptor served from ranged reads and writes: a writer's
     * bytes go to the guest as they come, and land when it closes.
     */
    private inner class Ranged(
        private val file: RangedFile,
        private val guest: GuestRecord,
        private val path: String,
        private val documentId: String,
        private val thread: HandlerThread
    ) : ProxyFileDescriptorCallback() {
        // The writer already saw an error, so it knows its save failed.
        private var failed = false

        override fun onGetSize(): Long = file.size

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int = io("read") {
            var n = 0
            while (n < size) {
                val got = file.read(offset + n, data, n, size - n)
                if (got == 0) break
                n += got
            }
            n
        }

        override fun onWrite(offset: Long, size: Int, data: ByteArray): Int = io("write") { file.write(offset, data, 0, size) }

        override fun onFsync() = io("fsync") { file.sync() }

        override fun onRelease() {
            try {
                if (file.changed && !failed) {
                    file.commit()
                    PendingUploads.saved(ctx, guest, path)
                    notifyChanged(parentOf(documentId))
                } else {
                    file.close()
                }
            } catch (e: Exception) {
                Log.e(TAG, "commit $documentId", e)
                PendingUploads.lost(ctx, guest, path)
            } finally {
                thread.quitSafely()
            }
        }

        private fun <T> io(op: String, block: () -> T): T = try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "$op $documentId: ${e.message}")
            failed = true
            throw ErrnoException(op, OsConstants.EIO)
        }
    }

    /**
     * For agents without ranged access: a local copy, uploaded when a writer
     * closes it (apps want seekable descriptors, which a stream isn't).
     */
    private fun openCopy(f: GuestFiles, guest: GuestRecord, documentId: String, p: String, mode: String): ParcelFileDescriptor {
        val pfdMode = ParcelFileDescriptor.parseMode(mode)
        val tmp = File.createTempFile("doc", null, documentsDir().apply { mkdirs() })
        // "w" and "wt" start empty; reading and appending need what's there.
        val copied = mode.contains('r') || mode.contains('a')
        if (copied) {
            try {
                call { f.read(p).use { input -> tmp.outputStream().use { input.copyTo(it, GuestFiles.COPY_BUFFER) } } }
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
        }
        if (!mode.contains('w')) {
            return ParcelFileDescriptor.open(tmp, pfdMode).also { tmp.delete() }
        }
        // An "rw" open that wrote nothing needn't upload the whole file again.
        val unchanged = if (copied) tmp.length() to tmp.lastModified() else null
        return ParcelFileDescriptor.open(tmp, pfdMode, io) { e ->
            if (e != null) {
                Log.w(TAG, "$documentId: writer failed, not uploading", e)
                tmp.delete()
                return@open
            }
            if (unchanged == tmp.length() to tmp.lastModified()) {
                tmp.delete()
                return@open
            }
            try {
                tmp.inputStream().use { input -> f.write(p, tmp.length()).use { input.copyTo(it, GuestFiles.COPY_BUFFER) } }
                tmp.delete()
                PendingUploads.saved(ctx, guest, p)
                notifyChanged(parentOf(documentId))
            } catch (t: Exception) {
                Log.e(TAG, "upload $documentId", t)
                PendingUploads.keep(ctx, guest, p, tmp)
            }
        }
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val (guest, parentPath) = split(parentDocumentId)
        val dir = mimeType == Document.MIME_TYPE_DIR
        var name = displayName
        if (!dir && !name.contains('.')) {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)?.let { name = "$name.$it" }
        }
        val made = call { filesFor(guest).create(parentPath, name, dir) }
        notifyChanged(parentDocumentId)
        return docId(guest, made.path)
    }

    override fun deleteDocument(documentId: String) {
        val (guest, path) = split(documentId)
        call { filesFor(guest).delete(path) }
        notifyChanged(parentOf(documentId))
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val (guest, path) = split(documentId)
        val renamed = call { filesFor(guest).rename(path, displayName) }
        notifyChanged(parentOf(documentId))
        return docId(guest, renamed.path)
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean = documentIsChild(parentDocumentId, documentId)

    override fun getDocumentType(documentId: String): String = if (splitDocId(documentId)?.second == "") {
        Document.MIME_TYPE_DIR
    } else {
        queryDocument(documentId, arrayOf(Document.COLUMN_MIME_TYPE)).use {
            it.moveToFirst()
            it.getString(0)
        }
    }

    private fun row(c: MatrixCursor, guest: String, f: GuestFile) {
        var flags = 0
        if (f.writable) {
            flags = if (f.dir) Document.FLAG_DIR_SUPPORTS_CREATE else Document.FLAG_SUPPORTS_WRITE
            if (f.path.isNotEmpty()) flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        }
        c.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, docId(guest, f.path))
            add(Document.COLUMN_DISPLAY_NAME, f.name.ifEmpty { record(guest)?.name ?: ctx.getString(R.string.app_name) })
            add(Document.COLUMN_MIME_TYPE, if (f.dir) Document.MIME_TYPE_DIR else mimeTypeOf(f.name))
            add(Document.COLUMN_SIZE, if (f.dir) null else f.size)
            add(Document.COLUMN_LAST_MODIFIED, f.mtime.takeIf { it > 0 })
            add(Document.COLUMN_FLAGS, flags)
        }
    }

    private fun notifyChanged(parentDocumentId: String) {
        ctx.contentResolver.notifyChange(DocumentsContract.buildChildDocumentsUri(authority(ctx), parentDocumentId), null)
    }

    /** Agent failures surface as FileNotFoundException, which DocumentsUI shows. */
    private fun <T> call(block: () -> T): T = try {
        block()
    } catch (e: FileNotFoundException) {
        throw e
    } catch (e: Exception) {
        throw FileNotFoundException(e.message).apply { initCause(e) }
    }

    companion object {
        private const val TAG = "GuestDocuments"
        private const val ROOT = "guest"
        private val ROOT_COLUMNS = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON
        )
        private val DOCUMENT_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS
        )

        fun authority(context: Context) = "${context.packageName}.files"

        /** The root id for [guest]; local keeps [ROOT] so pinned bookmarks stay valid. */
        fun rootId(guest: String): String = if (guest == GuestRecord.LOCAL_ID) ROOT else "$ROOT:$guest"

        /** The local guest's ids are the bare paths they were before guest records, so its kept grants still work. */
        fun docId(guest: String, path: String) = if (guest == GuestRecord.LOCAL_ID) "/$path" else "@$guest/$path"

        /** The guest and path [docId] names, or null if it isn't a document id. */
        internal fun splitDocId(docId: String): Pair<String, String>? = when {
            docId.startsWith("/") -> GuestRecord.LOCAL_ID to docId.removePrefix("/")
            docId.startsWith("@") && '/' in docId -> docId.substring(1).substringBefore('/') to docId.substringAfter('/')
            else -> null
        }

        /** Whether [child] is below [parent], in the same guest. */
        internal fun documentIsChild(parent: String, child: String): Boolean {
            val (parentGuest, parentPath) = splitDocId(parent) ?: return false
            val (childGuest, childPath) = splitDocId(child) ?: return false
            return parentGuest == childGuest && (parentPath.isEmpty() || childPath.startsWith("$parentPath/"))
        }

        internal fun parentOf(docId: String): String {
            val (guest, path) = splitDocId(docId) ?: return docId
            return docId(guest, path.substringBeforeLast('/', ""))
        }

        /** Tells pickers the root changed, e.g. when the VM starts or stops. */
        fun rootsChanged(context: Context) {
            context.contentResolver.notifyChange(DocumentsContract.buildRootsUri(authority(context)), null)
        }
    }
}
