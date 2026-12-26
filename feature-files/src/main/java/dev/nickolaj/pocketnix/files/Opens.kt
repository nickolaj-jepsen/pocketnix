package dev.nickolaj.pocketnix.files

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.featureHost
import dev.nickolaj.pocketnix.core.mimeTypeOf
import dev.nickolaj.pocketnix.core.peerText
import java.io.File
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/** Builds an activity's intent against the app's context, only when it starts or a notice needs it. */
typealias IntentOf = (Context) -> Intent

/** Where [Opens] starts activities: Android's. */
interface Starter {
    /** Starts the activity [intent] builds; false when Android refuses. */
    fun start(intent: IntentOf): Boolean

    /** Posts a notice titled [title] that starts [intent]'s activity when tapped. */
    fun notice(title: String, body: String, intent: IntentOf)

    /** Starts [intent]'s activity at the user's own request; says so when no app takes [what]. */
    fun startChosen(intent: IntentOf, what: String)
}

/**
 * Opens and shares on Android, for the guest (its open, share, pick and save
 * pushes) and for the terminal's links: docs/architecture.md, Integrations.
 * A start the guest asks for while the app isn't in the [foreground]
 * (`AppForeground.visible`) becomes a notice, since Android lets only an app
 * in front start activities.
 */
class Opens(
    private val foreground: StateFlow<Boolean>,
    private val starter: Starter,
    private val guestId: () -> String?,
    private val hostname: () -> String?
) {
    constructor(foreground: StateFlow<Boolean>, starter: Starter, hostname: () -> String?) : this(foreground, starter, { null }, hostname)
    private val host get() = hostname() ?: "the guest"

    /** Acts on an open push: a URL, or a path under the files root. */
    fun open(msg: JSONObject) {
        val url = msg.optString("url")
        if (url.isNotEmpty()) openUrl(url) else openDocument(msg.optString("path"))
    }

    /** Acts on a share push: paths under the files root, or text. */
    fun share(msg: JSONObject) {
        val paths = msg.optJSONArray("paths")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
        if (paths.isEmpty()) {
            shareText(msg.optString("text"))
        } else {
            shareFiles({ c -> paths.map { documentUri(c, it, guestId()) } }, paths.map(::mimeTypeOf), peerText(paths.joinToString(", ")))
        }
    }

    /** Acts on a pick or save push: Android's document picker, through [PickerActivity]. */
    fun pickOrSave(msg: JSONObject) {
        val (title, body) = if (msg.optString("type") == Wire.TYPE_PICK) "Pick files for $host" to "Tap to choose" else "Save ${peerText(msg.optString("name"))} from $host" to "Tap to choose where"
        startOrNotify(title, body) { PickerActivity.intent(it, msg, guestId()) }
    }

    /**
     * Opens [url]: a guest's request through a chooser, or with [chosen] (a
     * link the user picked in the app) straight in its default app.
     */
    fun openUrl(url: String, chosen: Boolean = false) = open(url, chosen) {
        Intent(Intent.ACTION_VIEW, url.toUri()).apply {
            // Without a chooser, only activities that declare themselves safe for links (browsers and the like) may take it.
            if (chosen) addCategory(Intent.CATEGORY_BROWSABLE)
        }
    }

    /** Opens the document at [path], relative to the files root, as [openUrl] does. */
    fun openDocument(path: String, chosen: Boolean = false) = open(path, chosen) { c ->
        Intent(Intent.ACTION_VIEW).setDataAndType(documentUri(c, path, guestId()), mimeTypeOf(path)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun open(rawWhat: String, chosen: Boolean, intent: IntentOf) {
        val what = peerText(rawWhat)
        if (chosen) {
            starter.startChosen({ c -> intent(c).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }, what)
        } else {
            startOrNotify("Open from $host", what) { c -> chooser(intent(c)) }
        }
    }

    /**
     * Shares [text] through the share sheet; text too long for an intent
     * goes as a text file named after [name].
     */
    fun shareText(text: String, name: String = "text") {
        if (text.length <= MAX_INTENT_CHARS) {
            startOrNotify("Share from $host", peerText(text)) { chooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)) }
            return
        }
        val file = "$name-${System.currentTimeMillis()}.txt"
        shareFiles({ c -> listOf(FileProvider.getUriForFile(c, Transfers.clipAuthority(c), shareFile(c, file, text))) }, listOf("text/plain"), file)
    }

    /** Shares the content [uris], of MIME [types], through the share sheet. */
    private fun shareFiles(uris: (Context) -> List<Uri>, types: List<String>, what: String) {
        val distinct = types.distinct()
        val type = distinct.singleOrNull() ?: distinct.map { it.substringBefore('/') }.distinct().singleOrNull()?.let { "$it/*" } ?: "*/*"
        startOrNotify("Share from $host", what) { c ->
            val u = uris(c)
            val intent = if (u.size == 1) {
                Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, u[0])
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(u))
            }
            intent.setType(type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply {
                clipData = ClipData.newRawUri(null, u[0]).apply { u.drop(1).forEach { addItem(ClipData.Item(it)) } }
            }
            chooser(intent)
        }
    }

    /** Starts [intent]'s activity while the app is in the [foreground], else posts a notice titled [title] that does. */
    private fun startOrNotify(title: String, body: String, intent: IntentOf) {
        val once = intent.once()
        if (foreground.value && starter.start(once)) return
        starter.notice(title, body, once)
    }

    private companion object {
        // A <cache-path> of the clip provider (res/xml/clipboard_paths.xml), apart from the clipboard's, which a guest copy empties.
        const val SHARE_DIR = "share"
        const val SHARE_KEEP_MS = 24 * 60 * 60 * 1000L
        const val SHARE_KEEP_FILES = 10

        fun chooser(intent: Intent): Intent = Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun documentUri(c: Context, path: String, guest: String? = null): Uri = DocumentsContract.buildDocumentUri(GuestDocumentsProvider.authority(c), GuestDocumentsProvider.docId(guest ?: c.featureHost.guest.value.id, path))

        fun IntentOf.once(): IntentOf {
            var made: Intent? = null
            return { c -> made ?: this(c).also { made = it } }
        }

        /** Writes [text] to the share directory as [name]. */
        fun shareFile(c: Context, name: String, text: String): File {
            val dir = File(c.cacheDir, SHARE_DIR).apply { mkdirs() }
            val file = File(dir, name).apply { writeText(text) }
            val now = System.currentTimeMillis()
            // A receiving app may still be reading a recent share, so only old ones, or those past the newest few, go.
            dir.listFiles()?.sortedByDescending { it.lastModified() }?.forEachIndexed { i, f ->
                if (f != file && (i >= SHARE_KEEP_FILES || now - f.lastModified() > SHARE_KEEP_MS)) f.delete()
            }
            return file
        }
    }
}

/** A clip or an intent goes through one binder transaction (~1 MB, UTF-16): more throws. */
internal const val MAX_INTENT_CHARS = 100_000

/** [Starter] on the app's [context]; [notice] posts the guest's notices. */
class AndroidStarter(private val context: Context, private val notice: (title: String, body: String, start: Intent) -> Unit) : Starter {
    override fun start(intent: IntentOf): Boolean = runCatching { context.startActivity(intent(context)) }.isSuccess

    override fun notice(title: String, body: String, intent: IntentOf) = notice(title, body, intent(context))

    override fun startChosen(intent: IntentOf, what: String) {
        try {
            context.startActivity(intent(context))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "No app opens $what", Toast.LENGTH_LONG).show()
        }
    }
}
