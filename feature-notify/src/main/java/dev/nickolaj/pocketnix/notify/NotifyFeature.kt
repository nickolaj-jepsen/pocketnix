package dev.nickolaj.pocketnix.notify

import android.util.Log
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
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
    val actions: List<Pair<String, String>>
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
            val a = msg.optJSONArray("actions")
            return GuestNotification(
                id = id,
                title = msg.optString("title"),
                body = msg.optString("body"),
                appName = msg.optString("appName"),
                urgency = msg.optString("urgency").ifEmpty { "normal" },
                actions = if (a == null) emptyList() else (0 until a.length()).map { a.getJSONObject(it) }.map { it.optString("key") to it.optString("label") }
            )
        }
    }
}

/** Where guest notifications are shown: Android's notifications on the phone. */
interface GuestNotices {
    /** Posts [n] of [guest], replacing that guest's one with its id. */
    fun post(guest: String, n: GuestNotification)

    /** Withdraws [guest]'s notification with id [id]. */
    fun cancel(guest: String, id: Long)

    /** Shows a line that can't be answered: an older agent's notification, which has no id, or the app's own. */
    fun notice(title: String, body: String)
}

/**
 * Guest notifications on the phone: the agent's notify pushes become
 * [notices], and what the user does with one goes back through [answer], to
 * the guest that posted it or to nobody. Agent ids count up per agent, so they
 * mean nothing to another guest.
 */
class NotifyFeature(private val notices: GuestNotices) : Feature {
    override val id = Wire.FEATURE_NOTIFY

    private class Live(val guest: String, val control: ControlChannel, val scope: CoroutineScope)

    // Null while detached.
    @Volatile private var live: Live? = null

    override val events: Map<String, (JSONObject) -> Unit> = mapOf(
        Wire.TYPE_NOTIFY to ::notified,
        Wire.TYPE_NOTIFY_CLOSE to { ev -> live?.let { notices.cancel(it.guest, ev.optLong("notification")) } }
    )

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        live = Live(host.guest.value.id, host.control, scope)
    }

    override fun detach(closeWindows: Boolean) {
        live = null
    }

    private fun notified(ev: JSONObject) {
        val guest = live?.guest ?: return
        val n = GuestNotification.parse(ev)
        if (n != null) notices.post(guest, n) else notices.notice(ev.optString("title"), ev.optString("body"))
    }

    /**
     * Tells [guest] what became of its notification [id]: the user chose
     * action [key], or (null) dismissed it. Dropped while detached, and while
     * another guest is active; a chosen action says so, or the tap would seem to do nothing.
     */
    fun answer(guest: String, id: Long, key: String?) {
        val l = live
        if (l == null || l.guest != guest) {
            Log.i(TAG, "dropped an answer for guest $guest: ${l?.guest ?: "none"} is active")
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
            runCatching { l.control.call(req) }.onFailure { Log.w(TAG, "${req.optString("type")}: ${it.message}") }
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
