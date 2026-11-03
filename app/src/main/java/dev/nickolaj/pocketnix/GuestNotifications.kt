package dev.nickolaj.pocketnix

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import dev.nickolaj.pocketnix.core.GUEST_CHANNEL
import dev.nickolaj.pocketnix.core.R as CoreR
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.notify.GuestNotices
import dev.nickolaj.pocketnix.notify.GuestNotification
import dev.nickolaj.pocketnix.notify.NotifyFeature

/**
 * Posts and withdraws [GuestNotification]s. Its actions and a dismissal go
 * through [GuestNotificationReceiver] to the guest ([NotifyFeature.answer]).
 */
class GuestNotifications(private val context: Context, private val hostname: () -> String?) : GuestNotices {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private var nextNotice = NOTICE_BASE

    init {
        // Null only in JVM tests, which build the real features.
        manager?.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL, context.getString(R.string.guest_channel), NotificationManager.IMPORTANCE_DEFAULT),
                NotificationChannel(CHANNEL_LOW, context.getString(R.string.guest_low_channel), NotificationManager.IMPORTANCE_LOW),
                NotificationChannel(CHANNEL_CRITICAL, context.getString(R.string.guest_critical_channel), NotificationManager.IMPORTANCE_HIGH)
            )
        )
    }

    override fun post(n: GuestNotification) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val content = if (n.hasDefault) {
            answer(n.id, GuestNotification.DEFAULT_ACTION)
        } else {
            // Opens the app (a receiver may not start an activity) and tells the guest it was dismissed.
            val open = Intent(context, MainActivity::class.java)
                .setData(uri(n.id, "open"))
                .putExtra(MainActivity.EXTRA_GUEST_NOTIFICATION, n.id)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            PendingIntent.getActivity(context, 0, open, FLAGS)
        }
        val dismissed = Intent(context, GuestNotificationReceiver::class.java)
            .setAction(GuestNotificationReceiver.ACTION_DISMISSED)
            .setData(uri(n.id, null))
            .putExtra(GuestNotificationReceiver.EXTRA_ID, n.id)
        val b = Notification.Builder(context, channel(n.urgency))
            .setSmallIcon(CoreR.drawable.ic_pocketnix)
            .setContentTitle(n.title.ifEmpty { n.appName.ifEmpty { hostname() ?: "pocketnix" } })
            .setContentText(n.body)
            .setStyle(Notification.BigTextStyle().bigText(n.body))
            .setSubText(listOfNotNull(hostname(), n.appName.takeIf { it.isNotEmpty() }).joinToString(" · ").ifEmpty { null })
            .setContentIntent(content)
            .setDeleteIntent(PendingIntent.getBroadcast(context, 0, dismissed, FLAGS))
            .setAutoCancel(true)
            // A replacement (a progress update) doesn't ring again.
            .setOnlyAlertOnce(true)
        for ((key, label) in n.buttons.take(MAX_BUTTONS)) {
            b.addAction(Notification.Action.Builder(null, label.ifEmpty { key }, answer(n.id, key)).build())
        }
        manager.notify(TAG, n.androidId, b.build())
    }

    override fun cancel(id: Long) = manager.cancel(TAG, id.toInt())

    override fun notice(title: String, body: String) = notice(title, body, null)

    /**
     * Shows a notice for the guest, titled [title] (the hostname when empty),
     * that starts [start] when tapped, or opens the app.
     */
    fun notice(title: String, body: String, start: Intent?) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        synchronized(this) {
            val id = nextNotice++
            if (nextNotice >= NOTICE_BASE + MAX_NOTICES) nextNotice = NOTICE_BASE
            val open = if (start != null) {
                PendingIntent.getActivity(context, id, start, FLAGS)
            } else {
                PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            }
            val n = Notification.Builder(context, CHANNEL)
                .setSmallIcon(CoreR.drawable.ic_pocketnix)
                .setContentTitle(title.ifEmpty { hostname() ?: "pocketnix" })
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setSubText(hostname())
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            manager.notify(id, n)
        }
    }

    private fun answer(id: Long, key: String): PendingIntent {
        val i = Intent(context, GuestNotificationReceiver::class.java)
            .setAction(GuestNotificationReceiver.ACTION_CHOSEN)
            .setData(uri(id, key))
            .putExtra(GuestNotificationReceiver.EXTRA_ID, id)
            .putExtra(GuestNotificationReceiver.EXTRA_KEY, key)
        return PendingIntent.getBroadcast(context, 0, i, FLAGS)
    }

    companion object {
        // Tagged, so guest ids don't collide with the app's own notification ids. The CLI's guestNotificationTag mirrors it.
        const val TAG = "guest"

        /** See [GUEST_CHANNEL]. */
        const val CHANNEL = GUEST_CHANNEL
        const val CHANNEL_LOW = "guest-low"
        const val CHANNEL_CRITICAL = "guest-critical"
        private const val MAX_BUTTONS = 3

        // Untagged notices' ids, clear of the VM service's and the tabs' notification ids.
        private const val NOTICE_BASE = 100_000
        private const val MAX_NOTICES = 50
        private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

        /** The channel of a notification of [urgency]. */
        fun channel(urgency: String): String = when (urgency) {
            "low" -> CHANNEL_LOW
            "critical" -> CHANNEL_CRITICAL
            else -> CHANNEL
        }

        // PendingIntents differ by data, not extras: one per notification and action.
        private fun uri(id: Long, key: String?): Uri = Uri.Builder().scheme("pocketnix-notification").authority(id.toString()).apply { if (key != null) appendPath(key) }.build()
    }
}

/** A guest notification's action or dismissal; not exported, only its own PendingIntents reach it. */
class GuestNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        runCatching {
            val id = intent.getLongExtra(EXTRA_ID, 0)
            if (id == 0L) return
            when (intent.action) {
                ACTION_CHOSEN -> {
                    // Android removes a notification on its own tap (auto-cancel), not on a button.
                    context.getSystemService(NotificationManager::class.java).cancel(GuestNotifications.TAG, id.toInt())
                    context.requireFeature<NotifyFeature>().answer(id, intent.getStringExtra(EXTRA_KEY) ?: return)
                }

                ACTION_DISMISSED -> context.requireFeature<NotifyFeature>().answer(id, null)
            }
        }.onFailure { Log.e(TAG, "guest notification answer", it) }
    }

    companion object {
        private const val TAG = "GuestNotification"
        const val ACTION_CHOSEN = "dev.nickolaj.pocketnix.action.GUEST_NOTIFICATION_CHOSEN"
        const val ACTION_DISMISSED = "dev.nickolaj.pocketnix.action.GUEST_NOTIFICATION_DISMISSED"
        const val EXTRA_ID = "dev.nickolaj.pocketnix.extra.ID"
        const val EXTRA_KEY = "dev.nickolaj.pocketnix.extra.KEY"
    }
}
