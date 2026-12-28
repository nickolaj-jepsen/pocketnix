package dev.nickolaj.pocketnix.files

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.GuestFiles
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.featureOf
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * The phone's half of a guest's pick or save (go/internal/protocol/transfers.go),
 * once the user has answered Android's document picker ([PickerActivity]):
 * over the [control] and [files] of the guest that asked, as a ref means
 * something only to that one ([transfersOf]).
 */
class Transfers(private val context: Context, private val control: ControlChannel, private val files: GuestFiles) {
    /** Sends the picked [uris] for the pick [ref], then ends it. Blocks. */
    fun picked(ref: String, uris: List<Uri>) {
        try {
            for (uri in uris) withSize(context, uri) { name, size, input -> files.share(name, size, input, ref) }
        } catch (e: Exception) {
            done(ref, error = e.message ?: e.toString())
            throw e
        }
        done(ref)
    }

    /** Writes the save [ref] to [uri], a document just created for it. Blocks. */
    fun saveTo(ref: String, uri: Uri) {
        try {
            files.fetch(ref) { _, _, input ->
                val out = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("can't write $uri")
                out.use { input.copyTo(it, GuestFiles.COPY_BUFFER) }
            }
        } catch (e: Exception) {
            discard(context, uri)
            throw e
        }
    }

    /** Ends the pick or save [ref] without files: the user backed out. Blocks. */
    fun cancel(ref: String) {
        done(ref, cancelled = true)
    }

    private fun done(ref: String, cancelled: Boolean = false, error: String? = null) {
        val req = JSONObject().put("type", Wire.TYPE_GUEST_DONE).put("ref", ref)
        if (cancelled) req.put("cancelled", true)
        if (error != null) req.put("error", error)
        runBlocking { control.call(req) }
    }

    companion object {
        /** Deletes [uri], which the picker made for a save that didn't come: it would stay, empty. Blocks. */
        internal fun discard(context: Context, uri: Uri) {
            runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
        }

        /** The clip provider's authority: guest copies and long shared texts, from the cache. */
        fun clipAuthority(context: Context) = "${context.packageName}.clipboard"

        /** Whether a requested MIME type, which may end in a wildcard subtype, covers [type]. */
        fun mimeMatches(want: String, type: String): Boolean {
            val w = want.substringBefore(';').trim().lowercase()
            val t = type.substringBefore(';').trim().lowercase()
            return w == t || w == "*/*" || (w.endsWith("/*") && t.startsWith(w.dropLast(1)))
        }
    }
}

/** The [Transfers] of [guest], or null while it's away: nobody else gets its answer. */
internal fun FeatureHost.transfersOf(guest: String, context: Context): Transfers? {
    val feature = featureOf<FilesFeature>(guest) ?: return null
    return Transfers(context, feature.control() ?: return null, feature.files() ?: return null)
}

/**
 * Opens [uri] and hands [block] its display name, size and bytes. A
 * provider that won't tell the size gets copied first: streams to the guest
 * send it up front.
 */
fun <T> withSize(context: Context, uri: Uri, block: (name: String, size: Long, input: InputStream) -> T): T {
    val resolver = context.contentResolver
    var name = "shared"
    var size = -1L
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            c.getString(0)?.let { name = it }
            if (!c.isNull(1)) size = c.getLong(1)
        }
    }
    if (size < 0) {
        val tmp = File.createTempFile("share", null, context.cacheDir)
        try {
            (resolver.openInputStream(uri) ?: throw IOException("can't read $uri")).use { input -> tmp.outputStream().use { input.copyTo(it) } }
            return tmp.inputStream().use { block(name, tmp.length(), it) }
        } finally {
            tmp.delete()
        }
    }
    return (resolver.openInputStream(uri) ?: throw IOException("can't read $uri")).use { block(name, size, it) }
}
