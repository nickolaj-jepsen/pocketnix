package dev.nickolaj.pocketnix.files

import android.content.ClipData
import android.util.Log
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.GuestFiles
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Android's clipboard as [ClipboardFeature] uses it: [AndroidClipboard] on the phone. */
interface PhoneClipboard {
    /**
     * Keeps [clip], Android's clipboard as the app sees it on focus (the only
     * time Android lets it read it), and returns what the guest is offered of
     * it: its text and MIME types. Null for a guest copy coming back.
     */
    fun seen(clip: ClipData): ClipSnapshot?

    /** Puts a guest's text copy on the clipboard, labelled [label], kept out of previews when [sensitive]. */
    fun putText(label: String, text: String, sensitive: Boolean)

    /**
     * Puts a guest's typed copy of [mime] on the clipboard, as [putText] does;
     * [fill] writes its bytes. A throw from [fill] is rethrown, and the
     * clipboard stays as it was.
     */
    fun putData(label: String, mime: String, sensitive: Boolean, fill: (OutputStream) -> Unit)

    /**
     * Hands [send] the size and bytes of the last seen clipboard's data of
     * [mime], which may end in a wildcard subtype. Throws when it has none.
     */
    fun <T> withData(mime: String, send: (size: Long, input: InputStream) -> T): T
}

/**
 * The guest's clipboard and Android's, kept in step (docs/architecture.md,
 * Integrations): a guest copy lands on [phone]'s clipboard, its typed data
 * fetched on a save stream; Android's clipboard goes to the guest on
 * [offer], its data only when a guest paste asks, on a share stream.
 *
 * A stopped guest's transfers still under way are closed; a link drop
 * leaves them be.
 */
class ClipboardFeature(private val phone: PhoneClipboard, private val appVersion: String) : Feature {
    override val id = Wire.FEATURE_CLIPBOARD

    private class Live(val control: ControlChannel, val scope: CoroutineScope, val files: GuestFiles, val streams: TrackedDialer, val hostname: () -> String?)

    @Volatile private var live: Live? = null

    /** What the guest has of the clipboard, so a clip isn't sent twice or handed straight back. */
    @Volatile private var sync = ClipboardSync()
    private val lock = Any()

    override val events: Map<String, (JSONObject) -> Unit> = mapOf(
        Wire.TYPE_GUEST_CLIPBOARD to ::guestText,
        Wire.TYPE_GUEST_CLIPBOARD_DATA to { ev -> io("guest clipboard") { guestData(it, ev) } },
        Wire.TYPE_CLIPBOARD_REQUEST to { ev -> io("clipboard request") { paste(it, ev) } }
    )

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        val dialer = host.dialer ?: return
        val streams = TrackedDialer(dialer)
        live = Live(host.control, scope, GuestFiles(streams, appVersion), streams) { host.control.config.value?.hostname }
    }

    override fun detach(closeWindows: Boolean) {
        val l = live ?: return
        live = null
        if (closeWindows) l.streams.closeAll()
    }

    /**
     * Hands Android's clipboard, as [clip], to the guest for a paste, unless
     * the guest has it already. Dropped while detached.
     */
    fun offer(clip: ClipSnapshot) {
        val before = sync
        if (!before.isNew(clip)) return
        val l = live ?: return
        l.scope.launch {
            if (runCatching { l.control.call(clip.request()) }.isSuccess) synchronized(lock) { sync = sync.afterSend(before, clip) }
        }
    }

    /** Hands Android's clipboard, read on focus ([PhoneClipboard.seen]), to the guest ([offer]). */
    fun clipboardSeen(clip: ClipData) {
        phone.seen(clip)?.let(::offer)
    }

    private fun guestText(ev: JSONObject) {
        val copy = GuestCopy.parse(ev) ?: return
        val text = copy.text.orEmpty().take(MAX_INTENT_CHARS)
        phone.putText(label(), text, copy.sensitive)
        copied(text)
    }

    private fun guestData(l: Live, ev: JSONObject) {
        phone.putData(label(), ev.optString("mime"), GuestCopy.parse(ev)?.sensitive == true) { out ->
            l.files.fetch(ev.optString("ref")) { _, _, input -> input.copyTo(out, GuestFiles.COPY_BUFFER) }
        }
        copied(null)
    }

    private suspend fun paste(l: Live, ev: JSONObject) {
        val ref = ev.optString("ref")
        try {
            phone.withData(ev.optString("mime")) { size, input -> l.files.share("clipboard", size, input, ref) }
        } catch (e: Exception) {
            runCatching { l.control.call(JSONObject().put("type", Wire.TYPE_GUEST_DONE).put("ref", ref).put("error", e.message ?: e.toString())) }
            throw e
        }
    }

    private fun copied(text: String?) = synchronized(lock) { sync = sync.guestCopied(text) }

    private fun label() = live?.hostname?.invoke() ?: "pocketnix"

    private fun io(what: String, block: suspend (Live) -> Unit) {
        val l = live ?: return
        l.scope.launch(Dispatchers.IO) { runCatching { block(l) }.onFailure { Log.w(TAG, "$what: ${it.message}") } }
    }

    private companion object {
        const val TAG = "ClipboardFeature"
    }
}
