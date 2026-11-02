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
    /** Posts [n], replacing the one with its id. */
    fun post(n: GuestNotification)

    /** Withdraws the notification with guest id [id]. */
    fun cancel(id: Long)

    /** Shows an older agent's notification, which has no id and can't be answered. */
    fun notice(title: String, body: String)
}

/**
 * Guest notifications on the phone: the agent's notify pushes become
 * [notices], and what the user does with one goes back through [answer].
 */
class NotifyFeature(private val notices: GuestNotices) : Feature {
    // nix/wire.nix's FeatureNotify.
    override val id = "notify"

    // The live link's control and attach scope; null while detached.
    @Volatile private var live: Pair<ControlChannel, CoroutineScope>? = null

    override val events: Map<String, (JSONObject) -> Unit> = mapOf(
        Wire.TYPE_NOTIFY to { ev -> GuestNotification.parse(ev)?.let(notices::post) ?: notices.notice(ev.optString("title"), ev.optString("body")) },
        Wire.TYPE_NOTIFY_CLOSE to { ev -> notices.cancel(ev.optLong("notification")) }
    )

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        live = host.control to scope
    }

    override fun detach(closeWindows: Boolean) {
        live = null
    }

    /**
     * Tells the guest what became of its notification [id]: the user chose
     * action [key], or (null) dismissed it. Dropped while detached.
     */
    fun answer(id: Long, key: String?) {
        val (control, scope) = live ?: return
        val req = if (key != null) {
            JSONObject().put("type", Wire.TYPE_NOTIFY_ACTION).put("notification", id).put("key", key)
        } else {
            JSONObject().put("type", Wire.TYPE_NOTIFY_CLOSED).put("notification", id).put("reason", CLOSED_DISMISSED)
        }
        scope.launch {
            // An older agent's "unknown request" is ControlChannel's to remember: it isn't asked again.
            runCatching { control.call(req) }.onFailure { Log.w(TAG, "${req.optString("type")}: ${it.message}") }
        }
    }

    private companion object {
        const val TAG = "NotifyFeature"

        // org.freedesktop.Notifications' "dismissed by the user".
        const val CLOSED_DISMISSED = 2
    }
}
