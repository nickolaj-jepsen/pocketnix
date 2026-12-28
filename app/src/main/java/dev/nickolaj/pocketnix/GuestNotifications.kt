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
import android.os.Bundle
import android.util.Log
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.EXTRA_NOTICE
import dev.nickolaj.pocketnix.core.GUEST_CHANNEL
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.PROBLEM_CHANNEL
import dev.nickolaj.pocketnix.core.R as CoreR
import dev.nickolaj.pocketnix.core.mainActivityNotice
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.notify.GuestNotices
import dev.nickolaj.pocketnix.notify.GuestNotification
import dev.nickolaj.pocketnix.notify.NotifyFeature
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Posts and withdraws [GuestNotification]s. Its actions and a dismissal go
 * through [GuestNotificationReceiver] to the guest ([NotifyFeature.answer]).
 */
class GuestNotifications(
    private val context: Context,
    /** Names each notification's host as Hosts does: a machine calls itself what it likes. */
    private val guests: GuestStore,
    /** Whether Android shows what goes to a channel. */
    private val shows: (channel: String) -> Boolean = { showsOn(context, it) }
) : GuestNotices {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private var nextNotice = NOTICE_BASE

    private val _unseen = MutableStateFlow<String?>(null)
    private var unseenTold = false

    // The channel of the last question Android wouldn't show, until it shows one.
    private var hides: String? = null

    /** The guest whose question Android wouldn't show, until [toldUnseen]. Another such question then sets it again only once one could show. */
    val unseen: StateFlow<String?> = _unseen.asStateFlow()

    init {
        // Null only in JVM tests, which build the real features.
        manager?.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL, context.getString(R.string.guest_channel), NotificationManager.IMPORTANCE_DEFAULT),
                NotificationChannel(CHANNEL_LOW, context.getString(R.string.guest_low_channel), NotificationManager.IMPORTANCE_LOW),
                NotificationChannel(CHANNEL_CRITICAL, context.getString(R.string.guest_critical_channel), NotificationManager.IMPORTANCE_HIGH),
                NotificationChannel(CHANNEL_PERMISSION, context.getString(R.string.guest_permission_channel), NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = context.getString(R.string.guest_permission_channel_description)
                },
                NotificationChannel(PROBLEM_CHANNEL, context.getString(R.string.problem_channel), NotificationManager.IMPORTANCE_DEFAULT)
            )
        )
    }

    override fun post(guest: String, n: GuestNotification, ask: Boolean): Boolean {
        val channel = channel(n)
        val shows = shows(channel)
        if (ask) sawQuestion(guest, channel, shows)
        if (!shows) return false
        val content = when {
            ask -> review(guest, n)

            n.hasDefault -> answer(guest, n.id, GuestNotification.DEFAULT_ACTION)

            else -> {
                // Opens the app (a receiver may not start an activity) and tells the guest it was dismissed: see [isNotificationTap].
                val open = Intent().setClassName(context, TAP_ALIAS)
                    .setData(uri(guest, n.id, "open"))
                    .putExtra(EXTRA_NOTICE, true)
                    .putExtra(GuestNotificationReceiver.EXTRA_GUEST, guest)
                    .putExtra(GuestNotificationReceiver.EXTRA_ID, n.id)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                PendingIntent.getActivity(context, 0, open, FLAGS)
            }
        }
        val dismissed = Intent(context, GuestNotificationReceiver::class.java)
            .setAction(GuestNotificationReceiver.ACTION_DISMISSED)
            .setData(uri(guest, n.id, null))
            .putExtra(GuestNotificationReceiver.EXTRA_GUEST, guest)
            .putExtra(GuestNotificationReceiver.EXTRA_ID, n.id)
        val machine = guests.find(guest)?.name
        val b = Notification.Builder(context, channel)
            .setSmallIcon(CoreR.drawable.ic_pocketnix)
            .setContentTitle(n.title.ifEmpty { n.appName.ifEmpty { machine ?: "pocketnix" } })
            .setContentText(n.body)
            .setStyle(Notification.BigTextStyle().bigText(n.body))
            .setSubText(listOfNotNull(machine, n.appName.takeIf { it.isNotEmpty() }).joinToString(" · ").ifEmpty { null })
            .setContentIntent(content)
            .setDeleteIntent(PendingIntent.getBroadcast(context, 0, dismissed, FLAGS))
            // A question stays until its answer.
            .setAutoCancel(!ask)
            // A replacement (a progress update) doesn't ring again.
            .setOnlyAlertOnce(true)
        // Android puts what is in no group, or in one without a summary, in one of its own, whose tap opens the app instead.
        val group = "${groupTag(guest)}:${n.id}"
        if (ask) b.addExtras(Bundle().apply { putBoolean(EXTRA_ASK, true) }).setGroup(group)
        for ((key, choice) in choices(n)) {
            val auth = key in n.auth
            val action = if (auth) review(guest, n) else answer(guest, n.id, key)
            b.addAction(Notification.Action.Builder(null, if (auth) "$choice…" else choice, action).setAuthenticationRequired(auth).build())
        }
        manager.notify(tag(guest), n.androidId, b.build())
        if (ask) {
            val summary = Notification.Builder(context, channel)
                .setSmallIcon(CoreR.drawable.ic_pocketnix)
                .setContentIntent(content)
                .setGroup(group)
                .setGroupSummary(true)
                .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
                .build()
            manager.notify(groupTag(guest), n.androidId, summary)
        }
        return true
    }

    private fun sawQuestion(guest: String, channel: String, shows: Boolean) {
        if (shows) return questionsShow()
        hides = channel
        if (!unseenTold) _unseen.value = guest
    }

    private fun questionsShow() {
        hides = null
        unseenTold = false
        _unseen.value = null
    }

    /** The app is in front again: with the questions allowed meanwhile, [unseen] has nothing left to ask for. Main thread, as [post] is. */
    fun lookAgain() {
        if (hides?.let(shows) == true) questionsShow()
    }

    /** The user has read of [unseen]. Main thread, as [post] is. */
    fun toldUnseen() {
        unseenTold = true
        _unseen.value = null
    }

    override fun asks(guest: String): Set<Long> = manager?.activeNotifications.orEmpty()
        .filter { it.tag == tag(guest) && it.notification.extras.getBoolean(EXTRA_ASK) }
        .map { it.id.toUInt().toLong() }
        .toSet()

    override fun cancel(guest: String, id: Long) {
        manager?.let { cancel(it, guest, id) }
    }

    override fun notice(guest: String, title: String, body: String) = notice(guest, title, body, null)

    override fun unanswered(guest: String) = notice(guest, "pocketnix", "Your answer may not have reached ${guests.find(guest)?.name ?: "the machine that asked"}.", null, PROBLEM_CHANNEL)

    /**
     * Shows a notice for [guest], titled [title] (the guest's name when empty),
     * that starts [start] when tapped, or opens the app.
     */
    fun notice(guest: String, title: String, body: String, start: Intent?, channel: String = CHANNEL) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val name = guests.find(guest)?.name
        synchronized(this) {
            val id = nextNotice++
            if (nextNotice >= NOTICE_BASE + MAX_NOTICES) nextNotice = NOTICE_BASE
            val open = if (start != null) {
                PendingIntent.getActivity(context, id, start, FLAGS)
            } else {
                PendingIntent.getActivity(context, 0, context.mainActivityNotice(), PendingIntent.FLAG_IMMUTABLE)
            }
            val n = Notification.Builder(context, channel)
                .setSmallIcon(CoreR.drawable.ic_pocketnix)
                .setContentTitle(title.ifEmpty { name ?: "pocketnix" })
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setSubText(name)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            manager.notify(id, n)
        }
    }

    /** Opens the question [n] of [guest] in full, on an unlocked phone only: the activity doesn't show over the lock screen. */
    private fun review(guest: String, n: GuestNotification): PendingIntent {
        val i = ReviewQuestionActivity.intent(context, guest, guests.find(guest)?.name ?: guest, n).setData(uri(guest, n.id, null))
        return PendingIntent.getActivity(context, 0, i, FLAGS)
    }

    private fun answer(guest: String, id: Long, key: String): PendingIntent {
        val i = Intent(context, GuestNotificationReceiver::class.java)
            .setAction(GuestNotificationReceiver.ACTION_CHOSEN)
            .setData(uri(guest, id, key))
            .putExtra(GuestNotificationReceiver.EXTRA_GUEST, guest)
            .putExtra(GuestNotificationReceiver.EXTRA_ID, id)
            .putExtra(GuestNotificationReceiver.EXTRA_KEY, key)
        return PendingIntent.getBroadcast(context, 0, i, FLAGS)
    }

    companion object {
        // Tagged, so guest ids don't collide with the app's own notification ids. The CLI's guestNotificationTag mirrors it.
        const val TAG = "guest"

        // The activity-alias of MainActivity in the manifest, which no other app can start.
        const val TAP_ALIAS = "dev.nickolaj.pocketnix.GuestNotificationTap"

        private fun showsOn(context: Context, channel: String): Boolean {
            if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
            val manager = context.getSystemService(NotificationManager::class.java)
            return manager.areNotificationsEnabled() && manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
        }

        /** The Android tag of [guest]'s notifications, so another guest's same id neither replaces nor withdraws them. */
        fun tag(guest: String): String = if (guest == GuestRecord.LOCAL_ID) TAG else "$TAG:$guest"

        /** The Android tag of the summaries of [guest]'s questions, each in a group of its own. */
        private fun groupTag(guest: String): String = "question-group:$guest"

        /** Takes [guest]'s notification [id] down, with its group if it is a question. */
        fun cancel(manager: NotificationManager, guest: String, id: Long) {
            for (tag in listOf(tag(guest), groupTag(guest))) manager.cancel(tag, id.toInt())
        }

        /**
         * Whether a start of MainActivity is a tap on a notification without a
         * default action. The activity is exported, so only the [component]
         * tells: any app can send the extras. [flags] are the intent's, as
         * Recents replays the launching intent of a tap already answered.
         */
        fun isNotificationTap(component: String?, flags: Int): Boolean = component == TAP_ALIAS && flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

        /** See [GUEST_CHANNEL]. */
        const val CHANNEL = GUEST_CHANNEL
        const val CHANNEL_LOW = "guest-low"
        const val CHANNEL_CRITICAL = "guest-critical"
        const val CHANNEL_PERMISSION = "guest-permission"

        // On a posted question, which outlives this process.
        private const val EXTRA_ASK = "dev.nickolaj.pocketnix.extra.ASK"

        // Untagged notices' ids, clear of the VM service's and the tabs' notification ids.
        private const val NOTICE_BASE = 100_000
        private const val MAX_NOTICES = 50
        private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

        /**
         * The channel of [n]. One with an action that needs the unlock never pops up: a pop-up shows the buttons beside
         * one line of the text, so the action could cover something nobody saw.
         */
        fun channel(n: GuestNotification): String = when {
            n.auth.isNotEmpty() -> CHANNEL_PERMISSION
            n.urgency == "low" -> CHANNEL_LOW
            n.urgency == "critical" -> CHANNEL_CRITICAL
            else -> CHANNEL
        }

        /** The choices of [n] that show, in order: key to label. */
        fun choices(n: GuestNotification): List<Pair<String, String>> = n.buttons.take(Wire.MAX_ASK_CHOICES).map { (key, label) -> key to label.ifEmpty { key } }

        // PendingIntents differ by data, not extras: one per guest, notification and action.
        private fun uri(guest: String, id: Long, key: String?): Uri = Uri.Builder().scheme("pocketnix-notification").authority(id.toString()).apply { if (key != null) appendPath(key) }.appendQueryParameter("guest", guest).build()
    }
}

/** A guest notification's action or dismissal; not exported, only its own PendingIntents reach it. */
class GuestNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        runCatching {
            val id = intent.getLongExtra(EXTRA_ID, 0)
            val guest = intent.getStringExtra(EXTRA_GUEST)
            if (id == 0L || guest == null) return
            when (intent.action) {
                ACTION_CHOSEN -> choose(context, guest, id, intent.getStringExtra(EXTRA_KEY) ?: return)

                ACTION_DISMISSED -> {
                    GuestNotifications.cancel(context.getSystemService(NotificationManager::class.java), guest, id)
                    context.requireFeature<NotifyFeature>().answer(guest, id, null)
                }
            }
        }.onFailure { Log.e(TAG, "guest notification answer", it) }
    }

    companion object {
        private const val TAG = "GuestNotification"
        const val ACTION_CHOSEN = "dev.nickolaj.pocketnix.action.GUEST_NOTIFICATION_CHOSEN"
        const val ACTION_DISMISSED = "dev.nickolaj.pocketnix.action.GUEST_NOTIFICATION_DISMISSED"
        const val EXTRA_GUEST = "dev.nickolaj.pocketnix.extra.GUEST"
        const val EXTRA_ID = "dev.nickolaj.pocketnix.extra.ID"
        const val EXTRA_KEY = "dev.nickolaj.pocketnix.extra.KEY"

        /** Answers [guest]'s notification [id] with [key], and takes it down. */
        fun choose(context: Context, guest: String, id: Long, key: String) {
            // Android removes a notification on its own tap (auto-cancel), not on a button.
            GuestNotifications.cancel(context.getSystemService(NotificationManager::class.java), guest, id)
            context.requireFeature<NotifyFeature>().answer(guest, id, key)
        }
    }
}
