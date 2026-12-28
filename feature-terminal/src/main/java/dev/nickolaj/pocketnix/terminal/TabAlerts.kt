package dev.nickolaj.pocketnix.terminal

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.R as CoreR
import dev.nickolaj.pocketnix.core.mainActivityNotice
import dev.nickolaj.pocketnix.feature.terminal.R

/**
 * Session-aware tabs: an OSC 9/777 notification from a tab nobody watches,
 * or a bell while the shell isn't shown (the app in the background, or a
 * popped-out guest window in front), becomes an Android notification that
 * opens that tab. The dot in the bar is [Tab.attention].
 */
class TabAlerts(
    private val context: Context,
    /** What Hosts calls the guest the tabs are of. */
    private val hostName: () -> String,
    private val guestId: () -> String = { GuestRecord.LOCAL_ID }
) : Tabs.Alerts {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val lastBell = HashMap<Int, Long>()

    init {
        // Null only in JVM tests, which build the real features.
        manager?.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.terminal_channel), NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    override fun alert(tab: Tab, watched: Boolean, screenShown: Boolean, title: String?, body: String?) {
        val bell = body == null
        val now = SystemClock.elapsedRealtime()
        if (!shouldNotify(watched, screenShown, bell, lastBell[tab.id]?.let { now - it })) return
        if (bell) lastBell[tab.id] = now
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val guest = guestId()
        val intent = context.mainActivityNotice()
            .putExtra(EXTRA_TAB, tab.id)
            .putExtra(EXTRA_TAB_GUEST, guest)
            .setIdentifier("$guest:${tab.id}")
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(
            context,
            "$guest:${tab.id}".hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val where = "${hostName()} · ${tab.title}"
        val n = Notification.Builder(context, CHANNEL)
            .setSmallIcon(CoreR.drawable.ic_pocketnix)
            .setContentTitle(title?.takeIf { it.isNotEmpty() } ?: where)
            .setContentText(if (bell) "Bell" else body)
            .setSubText(if (title.isNullOrEmpty()) null else where)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        manager.notify(notifyTag(guest), NOTIFICATION_BASE + tab.id, n)
    }

    override fun seen(tab: Tab) {
        manager.cancel(notifyTag(guestId()), NOTIFICATION_BASE + tab.id)
    }

    companion object {
        /** On the main activity's intent: the tab a notification opens. */
        const val EXTRA_TAB = "dev.nickolaj.pocketnix.extra.TAB"

        /** On the main activity's intent: the guest owning [EXTRA_TAB]. */
        const val EXTRA_TAB_GUEST = "dev.nickolaj.pocketnix.extra.TAB_GUEST"

        private const val CHANNEL = "terminal"
        private const val NOTIFY_TAG = "terminal-tab"

        // Below this the VM service's notification.
        private const val NOTIFICATION_BASE = 1000
        private const val BELL_EVERY_MS = 30_000L

        internal fun notifyTag(guest: String): String = if (guest == GuestRecord.LOCAL_ID) NOTIFY_TAG else "$NOTIFY_TAG:$guest"

        /**
         * A notification asks to be seen, so it posts unless its tab is in
         * view; a bell is noisier (every failed completion rings), so it posts
         * only while the shell isn't [screenShown], at most once per
         * [BELL_EVERY_MS] a tab.
         */
        fun shouldNotify(watched: Boolean, screenShown: Boolean, bell: Boolean, sinceLastBellMs: Long?): Boolean = when {
            watched -> false
            !bell -> true
            screenShown -> false
            else -> sinceLastBellMs == null || sinceLastBellMs >= BELL_EVERY_MS
        }
    }
}
