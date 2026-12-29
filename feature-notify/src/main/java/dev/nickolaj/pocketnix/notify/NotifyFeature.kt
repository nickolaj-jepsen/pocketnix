package dev.nickolaj.pocketnix.notify

import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentException
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.peerText
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * A guest notification with an id (go/internal/protocol/notify.go): from
 * the guest's notification daemon, so it can be replaced, withdrawn and
 * answered.
 */
data class GuestNotification(
    /** The guest's id, a uint32. */
    val id: Long,
    val title: String,
    val body: String,
    val appName: String,
    /** low, normal or critical. */
    val urgency: String,
    /** Key to label, in order; "default" is the notification's own tap, not a button. */
    val actions: List<Pair<String, String>>,
    /** The keys of the actions Android may take only from an unlocked phone. */
    val auth: Set<String> = emptySet()
) {
    val buttons: List<Pair<String, String>> get() = actions.filter { it.first != DEFAULT_ACTION }
    val hasDefault: Boolean get() = actions.any { it.first == DEFAULT_ACTION }

    /** The Android notification id: stable per guest id, so a replacement replaces. */
    val androidId: Int get() = id.toInt()

    companion object {
        const val DEFAULT_ACTION = "default"

        /** The notify event's notification, its text fit to show in full, or null for an older agent's, which has no id. */
        fun parse(msg: JSONObject): GuestNotification? {
            val id = msg.optLong("notification")
            if (id == 0L) return null
            val a = msg.optJSONArray("actions") ?: JSONArray()
            val actions = (0 until a.length()).map { a.getJSONObject(it) }
            return GuestNotification(
                id = id,
                title = peerText(msg.optString("title"), Int.MAX_VALUE),
                // A tab may stand between the words of a command.
                body = peerText(msg.optString("body").replace('\t', ' '), Int.MAX_VALUE, keepLines = true),
                appName = peerText(msg.optString("appName")),
                urgency = msg.optString("urgency").ifEmpty { "normal" },
                actions = actions.map { it.optString("key") to peerText(it.optString("label")) },
                auth = actions.filter { it.optBoolean("auth") }.map { it.optString("key") }.toSet()
            )
        }
    }
}

/** Where guest notifications are shown: Android's notifications on the phone. */
interface GuestNotices {
    /**
     * Posts [n] of [guest], replacing that guest's one with its id; false when
     * Android won't show it. [ask] marks a question, which [asks] then finds.
     */
    fun post(guest: String, n: GuestNotification, ask: Boolean = false): Boolean

    /** Withdraws [guest]'s notification with id [id]. */
    fun cancel(guest: String, id: Long)

    /** The ids of [guest]'s questions Android now shows, an earlier process's included. */
    fun asks(guest: String): Set<Long>

    /** Shows an older agent's notification, which has no id and can't be answered. */
    fun notice(guest: String, title: String, body: String)

    /** Says that the user's answer to [guest] may be lost. */
    fun unanswered(guest: String)
}

/**
 * Guest notifications on the phone: the agent's notify pushes become
 * [notices], and what the user does with one goes back through [answer], to
 * the guest that posted it or to nobody. Agent ids count up per agent, so they
 * mean nothing to another guest.
 *
 * Beside the active guest it serves the watched ones ([watch]), each over a
 * link of its own that the caller keeps.
 *
 * The guest's open questions come whole on every change ([Wire.TYPE_ASKS]), so
 * one that ended while the link was down goes with the next push.
 */
open class NotifyFeature(
    private val notices: GuestNotices,
    /** Whether a [watch] of a guest follows once its session ends. */
    private val watchFollows: (guest: String) -> Boolean = { false }
) : Feature {
    override val id = Wire.FEATURE_NOTIFY

    private class Live(val guest: String, val control: ControlChannel, val scope: CoroutineScope)

    // Connected full-session links by guest id; may hold multiple hosts concurrently.
    private val connected = java.util.concurrent.ConcurrentHashMap<String, Live>()

    // The watched guests' links, by guest id. Main thread only.
    private val watched = HashMap<String, Live>()

    // The question ids of each guest that are on the phone, or were until the
    // user answered them, by guest id. Main thread only.
    private val shown = HashMap<String, MutableSet<Long>>()

    // Withdrawn questions, by guest id: Android withdraws one only after the
    // cancel returns, so [GuestNotices.asks] may still list it. Main thread only.
    private val withdrawn = HashMap<String, MutableSet<Long>>()

    // Called with the guest and id of each question that ends.
    private val overs = CopyOnWriteArrayList<(String, Long) -> Unit>()

    // Single-host attach compatibility: the guest attached via [attach], for [detach] and [events].
    @Volatile private var attachedGuest: String? = null
    private var last: String? = null

    private val pushes: Map<String, (String, JSONObject) -> Unit> = mapOf(
        Wire.TYPE_NOTIFY to ::notified,
        Wire.TYPE_NOTIFY_CLOSE to { guest, ev -> notices.cancel(guest, ev.optLong("notification")) },
        Wire.TYPE_ASKS to ::asked
    )

    override val events: Map<String, (JSONObject) -> Unit> = pushes.mapValues { (_, take) -> { ev -> attachedGuest?.let { take(it, ev) } } }

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        val guest = host.guest.value.id
        attachedGuest = guest
        last = guest
        connect(guest, host.control, scope)
    }

    override fun detach(closeWindows: Boolean) {
        val guest = attachedGuest ?: last
        attachedGuest = null
        if (guest != null) disconnect(guest, closeWindows)
        if (closeWindows) last = null
    }

    /** Registers a full-session link for [guest] until [disconnect]. Main thread only. */
    fun connect(guest: String, control: ControlChannel, scope: CoroutineScope) {
        connected[guest] = Live(guest, control, scope)
        findShown(guest)
    }

    /** Ends [guest]'s full-session link; withdraws open questions when [withdraw] and no watch holds [guest] or is to. Main thread only. */
    fun disconnect(guest: String, withdraw: Boolean) {
        connected.remove(guest)
        if (!withdraw) return
        // A watch carries on with its questions, or takes them down where it can't.
        if (guest !in watched && !watchFollows(guest)) takeDown(guest, shown.remove(guest).orEmpty())
    }

    /** [guest] is gone for good, so nothing can answer its questions, an earlier process's among them: they go. Main thread only. */
    fun forget(guest: String) {
        connected.remove(guest)
        unwatch(guest, withdraw = true)
    }

    /** Takes a push from connected guest [guest]. Main thread only. */
    fun pushedConnected(guest: String, ev: JSONObject) {
        if (connected.containsKey(guest)) pushes[ev.optString("type")]?.invoke(guest, ev)
    }

    /** Per-guest [NotifyFeature] adapter that forwards attach, detach, pushes and answers into this shared [NotifyFeature]. */
    fun sessionAdapter(guestId: String): NotifyFeature = object : NotifyFeature(notices) {
        override val events: Map<String, (JSONObject) -> Unit> = pushes.keys.associateWith { { ev -> this@NotifyFeature.pushedConnected(guestId, ev) } }

        override fun attach(host: FeatureHost, scope: CoroutineScope) = this@NotifyFeature.connect(guestId, host.control, scope)

        override fun detach(closeWindows: Boolean) = this@NotifyFeature.disconnect(guestId, closeWindows)

        override fun watch(guest: String, control: ControlChannel, scope: CoroutineScope) = this@NotifyFeature.watch(guest, control, scope)

        override fun unwatch(guest: String, withdraw: Boolean) = this@NotifyFeature.unwatch(guest, withdraw)

        override fun pushed(guest: String, ev: JSONObject) = this@NotifyFeature.pushed(guest, ev)

        override fun answer(guest: String, id: Long, key: String?) = this@NotifyFeature.answer(guest, id, key)
    }

    /**
     * Serves [guest], which isn't connected in full, over [control] until [unwatch]:
     * its pushes come through [pushed], and its answers go out in [scope]. Main
     * thread only, as are [unwatch] and [pushed].
     */
    open fun watch(guest: String, control: ControlChannel, scope: CoroutineScope) {
        watched[guest] = Live(guest, control, scope)
        findShown(guest)
    }

    /**
     * Ends [guest]'s [watch]. Its questions stay on the phone for the next link
     * to it, unless [withdraw]: then nothing can answer them, and they go.
     */
    open fun unwatch(guest: String, withdraw: Boolean = false) {
        watched.remove(guest)
        if (!withdraw || connected.containsKey(guest)) return
        // Also what an earlier process posted, without a watch in this one.
        takeDown(guest, shown.remove(guest).orEmpty() + notices.asks(guest))
    }

    private fun findShown(guest: String) {
        val listed = notices.asks(guest)
        val leaving = withdrawn.remove(guest).orEmpty() intersect listed
        if (leaving.isNotEmpty()) withdrawn[guest] = leaving.toMutableSet()
        shown[guest] = (listed - leaving).toMutableSet()
    }

    private fun takeDown(guest: String, ids: Set<Long>) {
        withdrawn.getOrPut(guest) { mutableSetOf() } += ids
        end(guest, ids)
    }

    private fun end(guest: String, ids: Set<Long>) {
        for (id in ids) {
            notices.cancel(guest, id)
            for (over in overs) over(guest, id)
        }
    }

    /** Calls [over] once [guest]'s question [id] takes no answer any more, at once if that is so already. Main thread only. */
    fun whenOver(guest: String, id: Long, over: () -> Unit): Closeable {
        // Android may still list one that has just ended. [shown] and [withdrawn] know, but not of a guest without a link since the app started.
        if (id !in notices.asks(guest) || shown[guest]?.contains(id) == false || withdrawn[guest]?.contains(id) == true) {
            over()
            return Closeable {}
        }
        lateinit var listener: (String, Long) -> Unit
        listener = { g, i -> if (g == guest && i == id && overs.remove(listener)) over() }
        overs += listener
        return Closeable { overs -= listener }
    }

    /**
     * Takes a push from watched guest [guest]. Only notifications and questions
     * do anything, whatever the guest sends: it isn't connected in full.
     */
    open fun pushed(guest: String, ev: JSONObject) {
        if (guest in watched) pushes[ev.optString("type")]?.invoke(guest, ev)
    }

    private fun link(guest: String): Live? = connected[guest] ?: watched[guest]

    private fun notified(guest: String, ev: JSONObject) {
        val n = GuestNotification.parse(ev)
        if (n != null) {
            notices.post(guest, n)
        } else if (connected.containsKey(guest)) {
            // An agent that can be watched sends an id.
            notices.notice(guest, ev.optString("title"), ev.optString("body"))
        }
    }

    private fun asked(guest: String, ev: JSONObject) {
        val list = ev.getJSONArray("asks")
        val open = (0 until list.length()).mapNotNull { runCatching { GuestNotification.parse(list.getJSONObject(it)) }.getOrNull() }
        val ids = shown.getOrPut(guest) { mutableSetOf() }
        val ended = ids - open.map { it.id }.toSet()
        ids -= ended
        end(guest, ended)
        for (n in open) {
            if (!ids.add(n.id)) continue
            withdrawn[guest]?.remove(n.id)
            // The guest mustn't wait for an answer to a question nobody sees.
            if (!notices.post(guest, n, ask = true)) answer(guest, n.id, null)
        }
    }

    /**
     * Tells [guest], active or watched, what became of its notification [id]:
     * the user chose action [key], or (null) dismissed it. A chosen action that
     * has no link to go over, or fails on it, says so, or the tap would seem to have worked.
     * A question whose answer didn't get through is posted again by the next push that has it.
     */
    open fun answer(guest: String, id: Long, key: String?) {
        val l = link(guest)
        if (l == null) {
            Log.i(TAG, "dropped an answer for guest $guest: no link to it")
            unanswered(guest, id, key)
            return
        }
        val req = if (key != null) {
            JSONObject().put("type", Wire.TYPE_NOTIFY_ACTION).put("notification", id).put("key", key)
        } else {
            JSONObject().put("type", Wire.TYPE_NOTIFY_CLOSED).put("notification", id).put("reason", CLOSED_DISMISSED)
        }
        // Undispatched: a link that ends before a dispatch would drop the answer without a word.
        l.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // Catches cancellation too: if the link ends mid-send, the user must hear it went unanswered.
            runCatching { l.control.call(req) }.onFailure {
                Log.w(TAG, "${req.optString("type")}: ${it.message}")
                // An older agent's "unknown request" is ControlChannel's to remember: it isn't asked again.
                val older = (it as? AgentException)?.code == Wire.CODE_UNKNOWN_REQUEST
                unanswered(guest, id, if (older) null else key)
            }
        }
    }

    /** Lets a question come back, and tells the user of a chosen action. */
    private fun unanswered(guest: String, id: Long, key: String?) {
        shown[guest]?.remove(id)
        if (key != null) notices.unanswered(guest)
    }

    private companion object {
        const val TAG = "NotifyFeature"

        // org.freedesktop.Notifications' "dismissed by the user".
        const val CLOSED_DISMISSED = 2
    }
}
