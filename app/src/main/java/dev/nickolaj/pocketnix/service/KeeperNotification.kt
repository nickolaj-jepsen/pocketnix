package dev.nickolaj.pocketnix.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import dev.nickolaj.pocketnix.core.R
import dev.nickolaj.pocketnix.core.VM_CHANNEL
import dev.nickolaj.pocketnix.core.mainActivityIntent
import dev.nickolaj.pocketnix.gui.StopActivity

/** The notification of a service that keeps a guest: [text], and a button [stopLabel] that stops the active one, if any. */
internal fun Context.keeperNotification(text: String, stopLabel: String?): Notification {
    val builder = Notification.Builder(this, VM_CHANNEL)
        .setSmallIcon(R.drawable.ic_pocketnix)
        .setContentTitle(getString(R.string.app_name))
        .setContentText(text)
        .setStyle(Notification.BigTextStyle().bigText(text))
        .setOngoing(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, mainActivityIntent(), PendingIntent.FLAG_IMMUTABLE))
    if (stopLabel != null) {
        // A stop with GUI windows open needs confirming, which only an activity can.
        val stop = PendingIntent.getActivity(this, 1, StopActivity.intent(this), PendingIntent.FLAG_IMMUTABLE)
        builder.addAction(Notification.Action.Builder(null, stopLabel, stop).build())
    }
    return builder.build()
}
