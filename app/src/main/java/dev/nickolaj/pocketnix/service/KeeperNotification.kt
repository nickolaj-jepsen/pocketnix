package dev.nickolaj.pocketnix.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import dev.nickolaj.pocketnix.core.R
import dev.nickolaj.pocketnix.core.VM_CHANNEL
import dev.nickolaj.pocketnix.core.mainActivityNotice
import dev.nickolaj.pocketnix.gui.StopActivity

/** The notification of a service that keeps guests, with a button for each of [stops]. */
internal fun Context.keeperNotification(title: String, text: String, stops: List<HostStop>): Notification {
    val builder = Notification.Builder(this, VM_CHANNEL)
        .setSmallIcon(R.drawable.ic_pocketnix)
        .setContentTitle(title)
        // Collapsed, it has one line.
        .setContentText(text.replace("\n", ", "))
        .setStyle(Notification.BigTextStyle().bigText(text))
        .setOngoing(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, mainActivityNotice(), PendingIntent.FLAG_IMMUTABLE))
    for (stop in stops) {
        // A stop may need confirming, which only an activity can.
        val ask = PendingIntent.getActivity(this, 1, StopActivity.intent(this, stop.id), PendingIntent.FLAG_IMMUTABLE)
        builder.addAction(Notification.Action.Builder(null, stop.label, ask).build())
    }
    return builder.build()
}
