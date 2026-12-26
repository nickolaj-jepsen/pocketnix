package dev.nickolaj.pocketnix.files

import android.content.ClipData
import android.util.Log
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.GuestFiles
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestScoped
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.runSuspendCatching
import java.io.IOException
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
     * [mime], which may end in a wildcard subtype. Throws when it has none, and
     * for a guest not [onPhone] when the clip it read is sensitive.
     */
    fun <T> withData(mime: String, onPhone: Boolean, send: (size: Long, input: InputStream) -> T): T

    /** Drops the clipboard last seen: [withData] has nothing to read until the next [seen]. */
    fun forget()
}

/**
 * The clip last seen and whether it's sensitive, as one value: a guest's paste on another
 * thread reads this while a focus changes it, so what it decides on is what it reads.
 */
class SeenClipboard<T : Any> {
    private class Seen<T>(val clip: T, val sensitive: Boolean)

    @Volatile private var seen: Seen<T>? = null

    fun keep(clip: T, sensitive: Boolean) {
        seen = Seen(clip, sensitive)
    }

    fun forget() {
        seen = null
    }

    /**
     * The clip, for a guest [onPhone] or not.
     *
     * @throws IOException when there is none, or it's sensitive and the guest is off the phone
     */
    fun forPaste(onPhone: Boolean): T {
        val s = seen ?: throw IOException("the app hasn't seen the clipboard yet")
        if (s.sensitive && !onPhone) throw IOException("the clipboard holds nothing for this guest")
        return s.clip
    }
}

/**
 * The guest's clipboard and Android's, kept in step (docs/architecture.md,
 * Integrations): a guest copy lands on [phone]'s clipboard, its typed data
 * fetched on a save stream; Android's clipboard goes to the guest on
 * [offer], its data only when a guest paste asks, on a share stream.
 *
 * A guest on the phone always has Android's clipboard. A guest off the phone
 * has it only once the user opted in for that machine ([optIn], per guest):
 * until then a focus doesn't read the clipboard ([focused]) and the
 * machine's pastes get nothing. Writing that consent — granting it or taking it
 * back — forgets what the app kept of Android's clipboard and for the next
 * attach, so giving it again before a new focus hands the
 * machine nothing of what it had. A clip marked sensitive doesn't cross by
 * itself to a guest off the phone, neither text nor types nor bytes: it stays
 * on the phone, where a deliberate paste into a tab can still take it.
 *
 * A stopped guest's transfers still under way are closed; a link drop
 * leaves them be.
 */
class ClipboardFeature(
    private val phone: PhoneClipboard,
    private val appVersion: String,
    private val guests: ClipboardGuests,
    /** Whether this feature's guest is the focused workspace; background hosts never read or overwrite Android's clipboard. */
    private val isFocused: () -> Boolean = { true }
) : Feature,
    GuestScoped {
    override val id = Wire.FEATURE_CLIPBOARD

    private val consent = ClipboardConsent(guests, ::forgetSeen)

    /** Whether a guest off the phone gets Android's clipboard, which is the user's choice per machine. */
    val optIn: Knob<Boolean> get() = consent.knob

    override val knobs: List<Knob<*>> = listOf(optIn)

    private class Live(val control: ControlChannel, val scope: CoroutineScope, val files: GuestFiles, val hostname: () -> String?, val served: Boolean, val onPhone: Boolean)

    @Volatile private var live: Live? = null

    // Outlive a link drop and the attach after it: only the guest's stop ends them.
    private val streams = OpenStreams()

    /** What the guest has of the clipboard, so a clip isn't sent twice or handed straight back. */
    @Volatile private var sync = ClipboardSync()

    /** A clip on its way to the guest, not yet in [sync]: a focus meanwhile doesn't send it again. */
    private var sending = ClipboardSync()

    /** The latest clip seen while detached, for [attach]. It stays in memory: never written out, logged or dumped. */
    private var pending: ClipSnapshot? = null

    /**
     * Android's clipboard is a sensitive clip the agent was never offered, which
     * [PhoneClipboard.withData] would still read: a guest's paste of a type the
     * agent lists from an earlier clip reaches it, and an agent off the phone may
     * ask for what it likes.
     */
    private var withheld = false
    private val lock = Any()

    override val events: Map<String, (JSONObject) -> Unit> = mapOf(
        Wire.TYPE_GUEST_CLIPBOARD to ::guestText,
        Wire.TYPE_GUEST_CLIPBOARD_DATA to { ev -> io("guest clipboard") { guestData(it, ev) } },
        Wire.TYPE_CLIPBOARD_REQUEST to { ev -> io("clipboard request") { paste(it, ev) } }
    )

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        val dialer = host.dialer ?: return
        val served = (host.link.value as? ControlChannel.Link.Up)?.serves(id) != false
        val l = Live(host.control, scope, GuestFiles(streams.over(dialer), appVersion), { host.control.config.value?.hostname }, served, host.engine.value.localDisk)
        val clip = synchronized(lock) {
            live = l
            sync = sync.newConnection()
            pending.also { pending = null }
        }
        clip?.let { send(l, it) }
    }

    override fun detach(closeWindows: Boolean) {
        synchronized(lock) {
            // Even if already detached (a guest's stop after a link drop): a kept clip isn't the next guest's.
            if (closeWindows) pending = null
            sending = ClipboardSync()
            live = null
        }
        if (closeWindows) streams.closeAll()
    }

    // A clip seen with no guest running isn't the next guest's, and what one guest has says nothing of another.
    override fun guestChanged(guest: GuestRecord) {
        synchronized(lock) {
            pending = null
            sync = ClipboardSync()
            withheld = false
        }
        phone.forget()
    }

    /**
     * A window of the app gained focus, the only time Android lets it [read] the
     * clipboard, null where it's empty. Android tells the user the app looked,
     * which is worth it only for a guest that takes the clip: a guest off the
     * phone that hasn't opted in leaves the clipboard alone. A deliberate paste
     * into a tab reads it whatever this decides ([Tabs.pasteClipboard]).
     */
    fun focused(read: () -> ClipData?) {
        if (isFocused() && syncs(onPhone())) clipboardSeen(read())
    }

    // Asked of the engine, as no link may be up to say.
    private fun onPhone() = guests.engine.localDisk

    /** Whether Android's clipboard goes to a guest [onPhone] by itself. */
    private fun syncs(onPhone: Boolean) = onPhone || consent.granted()

    /** Drops what the app kept of Android's clipboard and of a clip for the next attach: only a focus gives a guest a clip again. */
    fun forgetSeen() {
        // Before [withheld] ends: a paste meanwhile finds either the refusal or nothing.
        phone.forget()
        synchronized(lock) {
            pending = null
            withheld = false
        }
    }

    /**
     * Hands Android's clipboard, as [clip], to the guest for a paste, unless
     * the guest has it already, its agent doesn't serve the clipboard, or the
     * guest is off the phone and hasn't opted in ([optIn]).
     *
     * While detached, [clip] is kept for the next attach instead, in place of
     * any clip kept before. A sensitive one isn't kept, and still ends the one
     * before, which Android's clipboard no longer holds; until the next clip,
     * a guest's paste is refused rather than answered from it. A guest's stop
     * forgets the kept clip; a link drop doesn't. A sensitive clip goes no further
     * with a guest off the phone attached, and a paste there is refused the same way.
     *
     * A guest that wouldn't take [clip] keeps nothing of it either: consent
     * given later isn't one for a clip seen before it.
     */
    fun offer(clip: ClipSnapshot) {
        if (!isFocused() || !syncs(onPhone())) {
            synchronized(lock) { pending = null }
            return
        }
        val l = synchronized(lock) {
            val here = live
            withheld = clip.sensitive && here?.onPhone != true
            here ?: run {
                pending = clip.takeUnless { it.sensitive }
                return
            }
        }
        if (clip.sensitive && !l.onPhone) return
        send(l, clip)
    }

    /**
     * Hands Android's clipboard, read on focus ([PhoneClipboard.seen]), to the
     * guest ([offer]). A guest's copy coming back ends a kept clip, as a newer
     * clip does. Null is a clipboard found empty, as after a password manager's
     * clear: nothing of it stays here to paste, on any guest.
     */
    private fun clipboardSeen(clip: ClipData?) {
        if (clip == null) return forgetSeen()
        val seen = phone.seen(clip)
        if (seen != null) offer(seen) else synchronized(lock) { pending = null }
    }

    private fun send(l: Live, clip: ClipSnapshot) {
        if (!l.served || !syncs(l.onPhone)) return
        val mine = ClipboardSync().sent(clip)
        val before = synchronized(lock) {
            if (!sync.isNew(clip) || !sending.isNew(clip)) return
            sending = mine
            sync
        }
        l.scope.launch {
            // Checked again here: a consent taken back since the offer hands the machine nothing.
            val sent = syncs(l.onPhone) && runSuspendCatching { l.control.call(clip.request()) }.isSuccess
            synchronized(lock) {
                if (sending === mine) sending = ClipboardSync()
                if (sent) sync = sync.afterSend(before, clip)
            }
        }
    }

    private fun guestText(ev: JSONObject) {
        if (!isFocused()) return
        val copy = GuestCopy.parse(ev) ?: return
        val text = copy.text.orEmpty().take(MAX_INTENT_CHARS)
        phone.putText(label(), text, copy.sensitive)
        copied(text)
    }

    private fun guestData(l: Live, ev: JSONObject) {
        if (!isFocused()) return
        phone.putData(label(), ev.optString("mime"), GuestCopy.parse(ev)?.sensitive == true) { out ->
            l.files.fetch(ev.optString("ref")) { _, _, input -> input.copyTo(out, GuestFiles.COPY_BUFFER) }
        }
        copied(null)
    }

    private suspend fun paste(l: Live, ev: JSONObject) {
        val ref = ev.optString("ref")
        try {
            if (!isFocused()) throw IOException("this guest isn't focused")
            if (synchronized(lock) { withheld }) throw IOException("the clipboard holds nothing for this guest")
            // The last thing before the app reads its clipboard: a consent taken back meanwhile leaves nothing to answer with.
            if (!syncs(l.onPhone)) throw IOException("this machine's clipboard isn't synced with the phone")
            phone.withData(ev.optString("mime"), l.onPhone) { size, input -> l.files.share("clipboard", size, input, ref) }
        } catch (e: Exception) {
            runSuspendCatching { l.control.call(JSONObject().put("type", Wire.TYPE_GUEST_DONE).put("ref", ref).put("error", e.message ?: e.toString())) }
            throw e
        }
    }

    private fun copied(text: String?) = synchronized(lock) { sync = sync.guestCopied(text) }

    private fun label() = live?.hostname?.invoke() ?: "pocketnix"

    private fun io(what: String, block: suspend (Live) -> Unit) {
        val l = live ?: return
        l.scope.launch(Dispatchers.IO) { runSuspendCatching { block(l) }.onFailure { Log.w(TAG, "$what: ${it.message}") } }
    }

    private companion object {
        const val TAG = "ClipboardFeature"
    }
}
