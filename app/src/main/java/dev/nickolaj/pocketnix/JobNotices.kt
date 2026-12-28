package dev.nickolaj.pocketnix

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import dev.nickolaj.pocketnix.agent.GuestJob
import dev.nickolaj.pocketnix.core.PROBLEM_CHANNEL
import dev.nickolaj.pocketnix.core.R as CoreR
import dev.nickolaj.pocketnix.core.mainActivityNotice
import dev.nickolaj.pocketnix.core.peerText

/** How a run of a job ended. Anything but [again] counts as a run, so the job's next is an interval away. */
sealed interface JobEnd {
    /** It's to be tried again before that. */
    val again: Boolean get() = false

    data object Done : JobEnd

    data class Failed(val log: List<String>) : JobEnd

    /** Stopped at its limit, or given up on after that: then without a log. */
    data class Overrun(val log: List<String>) : JobEnd

    /** Stopped because the phone no longer had what [job] asks for. */
    data class Interrupted(val job: GuestJob) : JobEnd {
        override val again get() = true
    }

    /** The VM, or the app with it, ended under it. */
    data object CutOff : JobEnd

    /** The unit never ran. */
    data class NotStarted(val why: String) : JobEnd {
        override val again get() = true
    }

    /** The guest declares no such job any more, so nothing ran. */
    data object Gone : JobEnd
}

/** What the user reads of a run; a [low] one makes no sound. */
data class JobNotice(val title: String, val text: String, val low: Boolean) {
    /** Whether it's news where the job's last notice, titled [shown], is still up: a job that can't start is tried again all night. */
    fun alerts(shown: String?): Boolean = title != shown
}

/** The end of a log that a notification has room for. */
private const val LOG_CHARS = 4000

/** The notice of [job]'s [end], or null where there's nothing to tell. */
fun jobNotice(job: String, end: JobEnd): JobNotice? {
    fun notice(how: String, text: String = "", low: Boolean = false) = JobNotice(peerText("$job $how"), text, low)
    fun log(lines: List<String>) = peerText(lines.joinToString("\n").takeLast(LOG_CHARS), LOG_CHARS, keepLines = true)
    return when (end) {
        JobEnd.Done -> notice("finished", low = true)
        is JobEnd.Failed -> notice("failed", log(end.log))
        is JobEnd.Overrun -> notice("ran too long", log(end.log).ifEmpty { "It didn't stop when its time was up." })
        is JobEnd.Interrupted -> notice("was interrupted", "It runs again when the phone is ${wants(end.job)}.", low = true)
        JobEnd.CutOff -> notice("was cut off", "The VM went down while it ran.")
        is JobEnd.NotStarted -> notice("couldn't start", peerText(end.why))
        JobEnd.Gone -> null
    }
}

private fun wants(job: GuestJob) = listOfNotNull("charging".takeIf { job.charging }, "on an unmetered network".takeIf { job.unmetered }).joinToString(" and ")

/** Tells the user how the guest's jobs went. */
fun interface JobNotices {
    fun tell(job: String, end: JobEnd)
}

/** [JobNotices] as notifications, a job's newest in place of its last. [GuestNotifications] makes their channels. */
class AndroidJobNotices(private val context: Context, private val guestName: () -> String) : JobNotices {
    override fun tell(job: String, end: JobEnd) {
        val notice = jobNotice(job, end) ?: return
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val tag = "$TAG:$job"
        val shown = manager.activeNotifications.firstOrNull { it.tag == tag }?.notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val open = PendingIntent.getActivity(context, 0, context.mainActivityNotice(), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(context, if (notice.low) GuestNotifications.CHANNEL_LOW else PROBLEM_CHANNEL)
            .setSmallIcon(CoreR.drawable.ic_pocketnix)
            .setContentTitle(notice.title)
            .setContentText(notice.text)
            .setStyle(Notification.BigTextStyle().bigText(notice.text))
            .setSubText(peerText(guestName()))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(!notice.alerts(shown))
            .build()
        manager.notify(tag, 0, n)
    }

    private companion object {
        const val TAG = "job"
    }
}
