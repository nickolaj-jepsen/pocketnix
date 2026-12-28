package dev.nickolaj.pocketnix.gui

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import dev.nickolaj.pocketnix.core.AppForeground
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.R as CoreR
import dev.nickolaj.pocketnix.core.guestLifecycle
import dev.nickolaj.pocketnix.core.mainActivityIntent
import dev.nickolaj.pocketnix.core.mainActivityNotice
import dev.nickolaj.pocketnix.feature.gui.R

/** On the main activity's intent: the window a notification opens, as its [windowKeyId]. */
const val EXTRA_WINDOW = "dev.nickolaj.pocketnix.extra.WINDOW"

/** On the main activity's intent: the guest owning [EXTRA_WINDOW]. */
const val EXTRA_WINDOW_GUEST = "dev.nickolaj.pocketnix.extra.WINDOW_GUEST"

/** On the main activity's intent: go to the launcher, which shows what keeps the active guest from opening an app. */
const val EXTRA_LAUNCHER = "dev.nickolaj.pocketnix.extra.LAUNCHER"

/** Host [id]'s name where it needs telling: null while there's only one. */
internal fun List<GuestRecord>.nameIfSeveral(id: String): String? = if (size > 1) firstOrNull { it.id == id }?.name else null

/** What Android has of the guest's windows: their tasks, their notifications and the main screen. */
internal interface WindowTasks {
    /** The user is looking at pocketnix; only then does Android let it start an activity. */
    val visible: Boolean

    /** Opens the task of window [id] of compositor [instance]. */
    fun open(instance: String, id: Int)

    /** Whether window [id] has a task: one named after it, or [taskId], a launch's. */
    fun has(id: Int, taskId: Int): Boolean

    /** Brings task [taskId] forward; false when there's none. */
    fun toFront(taskId: Int): Boolean

    /** Removes window [id]'s task, and [taskId], a launch's; -1 for none. */
    fun remove(id: Int, taskId: Int)

    /** Tells the user that window [id], called [title], waits: a tap opens its task, or the main screen that has it [inApp]. */
    fun notify(instance: String, id: Int, title: String, inApp: Boolean)

    /** Takes back [notify]. */
    fun unnotify(id: Int)

    fun showMainScreen()
}

internal class AndroidWindowTasks(private val app: Context, private val guestId: () -> String = { GuestRecord.LOCAL_ID }) : WindowTasks {
    private val activities get() = app.getSystemService(ActivityManager::class.java)
    private val notifications get() = app.getSystemService(NotificationManager::class.java)

    override val visible: Boolean get() = AppForeground.process.visible.value

    override fun open(instance: String, id: Int) = app.startActivity(GuiWindowActivity.intent(app, instance, id, guest = guestId()))

    override fun has(id: Int, taskId: Int): Boolean {
        val g = guestId()
        return activities.appTasks.any { t ->
            // A launch's task shows its window under the launch's URI.
            runCatching { (t.windowId == id && t.windowGuest == g) || t.taskInfo.taskId == taskId }.getOrDefault(false)
        }
    }

    override fun toFront(taskId: Int): Boolean {
        val task = activities.appTasks.firstOrNull { runCatching { it.taskInfo.taskId }.getOrNull() == taskId } ?: return false
        task.moveToFront()
        return true
    }

    override fun remove(id: Int, taskId: Int) {
        val g = guestId()
        GuiWindowActivity.removeTasks(app) { it.windowId == id && it.windowGuest == g }
        // A launch's task names its app, not the window.
        if (taskId == -1) return
        for (t in activities.appTasks) runCatching { if (t.taskInfo.taskId == taskId) t.finishAndRemoveTask() }
    }

    override fun notify(instance: String, id: Int, title: String, inApp: Boolean) {
        // Without it the window still opens with pocketnix ([GuiSession.launchPending]).
        if (app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val g = guestId()
        val nm = notifications
        nm.createNotificationChannel(NotificationChannel(CHANNEL, app.getString(R.string.gui_channel), NotificationManager.IMPORTANCE_HIGH))
        val intent = if (inApp) mainScreenOn(windowKeyId(instance, id), g) else GuiWindowActivity.intent(app, instance, id, guest = g)
        val pi = PendingIntent.getActivity(app, "$g:$id".hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(app, CHANNEL)
            .setSmallIcon(CoreR.drawable.ic_pocketnix)
            .setContentTitle(title)
            .setContentText("Opened a window. Tap to show it.")
            .setSubText(app.guestLifecycle.guests.value.nameIfSeveral(g))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(notifyTag(g), id, n)
    }

    override fun unnotify(id: Int) = notifications.cancel(notifyTag(guestId()), id)

    override fun showMainScreen() = app.startActivity(mainScreen())

    private fun mainScreen(): Intent = app.mainActivityIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** The main screen, opened on [window] of [guest]. The identifier tells its PendingIntent from others for the main screen, which extras don't. */
    private fun mainScreenOn(window: String, guest: String): Intent = app.mainActivityNotice()
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        .putExtra(EXTRA_WINDOW, window)
        .putExtra(EXTRA_WINDOW_GUEST, guest)
        .setIdentifier("$guest:$window")

    private companion object {
        const val CHANNEL = "gui-windows"
        const val NOTIFY_TAG = "gui-window"

        fun notifyTag(guest: String): String = if (guest == GuestRecord.LOCAL_ID) NOTIFY_TAG else "$NOTIFY_TAG:$guest"
    }
}
