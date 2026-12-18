package dev.nickolaj.pocketnix.notify

import android.util.Log
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import kotlinx.coroutines.CoroutineScope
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

        /** The notify event's notification, or null for an older agent's, which has no id. */
        fun parse(msg: JSONObject): GuestNotification? {
            val id = msg.optLong("notification")
            if (id == 0L) return null
            val a = msg.optJSONArray("actions") ?: JSONArray()
            val actions = (0 until a.length()).map { a.getJSONObject(it) }
            return GuestNotification(
                id = id,
                title = msg.optString("title"),
                body = msg.optString("body"),
                appName = msg.optString("appName"),
                urgency = msg.optString("urgency").ifEmpty { "normal" },
                actions = actions.map { it.optString("key") to it.optString("label") },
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

    /** Shows a line that can't be answered: an older agent's notification, which has no id, or the app's own. */
    fun notice(title: String, body: String)
}

/**
 * Guest notifications on the phone: the agent's notify pushes become
 * [notices], and what the user does with one goes back through [answer], to
 * the guest that posted it or to nobody. Agent ids count up per agent, so they
 * mean nothing to another guest.
 *
 * The guest's open questions come whole on every change ([Wire.TYPE_ASKS]), so
 * one that ended while the link was down goes with the next push.
 */
class NotifyFeature(private val notices: GuestNotices) : Feature {
    override val id = Wire.FEATURE_NOTIFY

    private class Live(val guest: String, val control: ControlChannel, val scope: CoroutineScope)

    // Null while detached.
    @Volatile private var live: Live? = null

    // The question ids of each guest that are on the phone, or were until the
    // user answered them, by guest id. Main thread only.
    private val shown = HashMap<String, MutableSet<Long>>()

    // Whose questions a stop withdraws, also when a dropped link came first.
    private var last: String? = null

    override val events: Map<String, (JSONObject) -> Unit> = mapOf(
        Wire.TYPE_NOTIFY to ::notified,
        Wire.TYPE_NOTIFY_CLOSE to { ev -> live?.let { notices.cancel(it.guest, ev.optLong("notification")) } },
        Wire.TYPE_ASKS to ::asked
    )

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        val guest = host.guest.value.id
        live = Live(guest, host.control, scope)
        last = guest
        shown[guest] = notices.asks(guest).toMutableSet()
    }

    override fun detach(closeWindows: Boolean) {
        live = null
        if (!closeWindows) return
        last?.let { guest -> shown.remove(guest)?.forEach { notices.cancel(guest, it) } }
        last = null
    }

    private fun notified(ev: JSONObject) {
        val guest = live?.guest ?: return
        val n = GuestNotification.parse(ev)
        if (n != null) notices.post(guest, n) else notices.notice(ev.optString("title"), ev.optString("body"))
    }

    private fun asked(ev: JSONObject) {
        val guest = live?.guest ?: return
        val list = ev.getJSONArray("asks")
        val open = (0 until list.length()).mapNotNull { runCatching { GuestNotification.parse(list.getJSONObject(it)) }.getOrNull() }
        val ids = shown.getOrPut(guest) { mutableSetOf() }
        val ended = ids - open.map { it.id }.toSet()
        for (id in ended) notices.cancel(guest, id)
        ids -= ended
        for (n in open) {
            if (!ids.add(n.id)) continue
            // The guest mustn't wait for an answer to a question nobody sees.
            if (!notices.post(guest, n, ask = true)) answer(guest, n.id, null)
        }
    }

    /**
     * Tells [guest] what became of its notification [id]: the user chose
     * action [key], or (null) dismissed it. Dropped while detached, and while
     * another guest is active; a chosen action says so, or the tap would seem to do nothing.
     * A question whose answer didn't get through is posted again by the next push that has it.
     */
    fun answer(guest: String, id: Long, key: String?) {
        val l = live
        if (l == null || l.guest != guest) {
            Log.i(TAG, "dropped an answer for guest $guest: ${l?.guest ?: "none"} is active")
            shown[guest]?.remove(id)
            if (key != null) notices.notice(APP_NAME, UNANSWERED)
            return
        }
        val req = if (key != null) {
            JSONObject().put("type", Wire.TYPE_NOTIFY_ACTION).put("notification", id).put("key", key)
        } else {
            JSONObject().put("type", Wire.TYPE_NOTIFY_CLOSED).put("notification", id).put("reason", CLOSED_DISMISSED)
        }
        l.scope.launch {
            // An older agent's "unknown request" is ControlChannel's to remember: it isn't asked again.
            runCatching { l.control.call(req) }.onFailure {
                shown[guest]?.remove(id)
                Log.w(TAG, "${req.optString("type")}: ${it.message}")
            }
        }
    }

    private companion object {
        const val TAG = "NotifyFeature"
        const val APP_NAME = "pocketnix"
        const val UNANSWERED = "Nothing happened: that notification came from a guest the app isn't connected to now."

        // org.freedesktop.Notifications' "dismissed by the user".
        const val CLOSED_DISMISSED = 2
    }
}
