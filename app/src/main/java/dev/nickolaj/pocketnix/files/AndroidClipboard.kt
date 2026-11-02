package dev.nickolaj.pocketnix.files

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Android's clipboard for [ClipboardFeature]. Typed guest copies are kept
 * in the cache, served by the clip provider ([Transfers.clipAuthority]).
 */
class AndroidClipboard(private val context: Context) : PhoneClipboard {
    private val manager = context.getSystemService(ClipboardManager::class.java)

    /** Android's clipboard as the app last saw it (on focus), which a guest's typed paste reads. */
    @Volatile private var clip: ClipData? = null

    /**
     * Keeps [clip], Android's clipboard as the app sees it on focus (the
     * only time Android lets it read it), and returns what the guest is
     * offered of it: its text and MIME types. Null for a guest copy coming
     * back.
     */
    fun seen(clip: ClipData): ClipSnapshot? {
        if (clip.getItemAt(0).uri?.authority == Transfers.clipAuthority(context)) return null
        this.clip = clip
        val desc = clip.description
        val types = (0 until desc.mimeTypeCount).map { desc.getMimeType(it) }.distinct()
        // An image's "text" is its URI.
        val text = if (types.any { it.startsWith("text/") }) clip.getItemAt(0).coerceToText(context)?.toString().orEmpty() else ""
        val sensitive = desc.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true
        return ClipSnapshot(text, types, desc.timestamp, sensitive)
    }

    override fun putText(label: String, text: String, sensitive: Boolean) = set(ClipData.newPlainText(label, text), sensitive)

    override fun putData(label: String, mime: String, sensitive: Boolean, fill: (OutputStream) -> Unit) {
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin"
        val dir = File(context.cacheDir, CLIP_DIR).apply { mkdirs() }
        val file = File(dir, "clip-${System.currentTimeMillis()}.$ext")
        try {
            file.outputStream().use(fill)
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        val uri = FileProvider.getUriForFile(context, Transfers.clipAuthority(context), file)
        set(ClipData(ClipDescription(label, arrayOf(mime)), ClipData.Item(uri)), sensitive)
        // The previous copies aren't on the clipboard any more.
        dir.listFiles()?.filter { it != file }?.forEach { it.delete() }
    }

    override fun <T> withData(mime: String, send: (size: Long, input: InputStream) -> T): T {
        val c = clip ?: throw IOException("the app hasn't seen the clipboard yet")
        for (i in 0 until c.itemCount) {
            val item = c.getItemAt(i)
            val uri = item.uri
            if (uri != null) {
                val type = context.contentResolver.getType(uri) ?: continue
                if (!Transfers.mimeMatches(mime, type)) continue
                return withSize(context, uri) { _, size, input -> send(size, input) }
            }
            val text = when {
                item.htmlText != null && Transfers.mimeMatches(mime, "text/html") -> item.htmlText
                item.text != null && Transfers.mimeMatches(mime, "text/plain") -> item.text.toString()
                else -> continue
            }
            val bytes = text.toByteArray()
            return send(bytes.size.toLong(), bytes.inputStream())
        }
        throw IOException("the clipboard has no $mime any more")
    }

    private fun set(clip: ClipData, sensitive: Boolean) {
        if (sensitive) clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        manager.setPrimaryClip(clip)
    }

    private companion object {
        const val CLIP_DIR = "clipboard"
    }
}
