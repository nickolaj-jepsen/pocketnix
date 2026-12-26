package dev.nickolaj.pocketnix.forward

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
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.R as CoreR
import dev.nickolaj.pocketnix.core.featureHost
import dev.nickolaj.pocketnix.core.featureOf
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.feature.forward.R

/** Posts and withdraws [ForwardOffers]' offers; Allow, Dismiss and a swipe go through [ForwardOfferReceiver]. */
class OfferNotifications(private val context: Context) : OfferNotices {
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        // Null only in JVM tests, which build the real features.
        manager?.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.forward_offers_channel), NotificationManager.IMPORTANCE_DEFAULT))
        // Offers are this process's: one that outlived a crash (and the VM) can't be answered.
        guard("withdrawing stale offers") {
            manager.activeNotifications.filter { it.tag == TAG || it.tag?.startsWith("$TAG:") == true }.forEach { manager.cancel(it.tag, it.id) }
        }
    }

    override fun post(offer: ForwardOffers.Offer, phonePort: Int?, lan: Boolean, guest: GuestRecord) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val port = offer.port
        val where = when {
            phonePort == null -> "No phone port is free for it."
            lan -> "Allow forwards phone port $phonePort, on every network, to it."
            else -> "Allow forwards phone port $phonePort to it."
        }
        val text = listOfNotNull(offer.failure, where).joinToString(" ")
        val b = Notification.Builder(context, CHANNEL)
            .setSmallIcon(CoreR.drawable.ic_pocketnix)
            .setContentTitle("Guest port $port is listening")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            // The record's name: a machine calls itself what it likes.
            .setSubText(guest.name)
            .setDeleteIntent(answer(port, guest.id, ForwardOfferReceiver.ACTION_DISMISS))
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Allow", answer(port, guest.id, ForwardOfferReceiver.ACTION_ALLOW, lan)).build())
            .addAction(Notification.Action.Builder(null, "Dismiss", answer(port, guest.id, ForwardOfferReceiver.ACTION_DISMISS)).build())
        manager.notify(tag(guest.id), port, b.build())
    }

    override fun cancel(port: Int) = manager.cancel(TAG, port)

    override fun cancel(port: Int, guest: String?) = manager.cancel(tag(guest), port)

    private fun answer(port: Int, guest: String, action: String, shownLan: Boolean = false): PendingIntent {
        val i = Intent(context, ForwardOfferReceiver::class.java)
            .setAction(action)
            // PendingIntents differ by data, not extras: one per guest, port and answer.
            .setData(Uri.Builder().scheme("pocketnix-offer").authority(port.toString()).appendPath(action).appendQueryParameter("guest", guest).build())
            .putExtra(ForwardOfferReceiver.EXTRA_PORT, port)
            .putExtra(ForwardOfferReceiver.EXTRA_LAN, shownLan)
            .putExtra(ForwardOfferReceiver.EXTRA_GUEST, guest)
        return PendingIntent.getBroadcast(context, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private companion object {
        // Tagged, so ports don't collide with the app's other notification ids or another guest's same port.
        const val TAG = "forward-offer"
        const val CHANNEL = "forward-offers"

        fun tag(guest: String?): String = if (guest == null || guest == GuestRecord.LOCAL_ID) TAG else "$TAG:$guest"
    }
}

/** An offer's Allow, Dismiss or swipe; not exported, only its own PendingIntents reach it. */
class ForwardOfferReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = guard("forward offer ${intent.action}") {
        val port = intent.getIntExtra(EXTRA_PORT, 0)
        val guest = intent.getStringExtra(EXTRA_GUEST)
        if (port <= 0) return@guard
        val feature = guest?.let { context.featureHost.featureOf<ForwardFeature>(it) } ?: context.requireFeature<ForwardFeature>()
        when (intent.action) {
            ACTION_ALLOW -> feature.answerOfferLater(port, allow = true, shownLan = intent.getBooleanExtra(EXTRA_LAN, false), guest = guest)
            ACTION_DISMISS -> feature.answerOfferLater(port, allow = false, guest = guest)
        }
    }

    companion object {
        const val ACTION_ALLOW = "dev.nickolaj.pocketnix.action.FORWARD_OFFER_ALLOW"
        const val ACTION_DISMISS = "dev.nickolaj.pocketnix.action.FORWARD_OFFER_DISMISS"
        const val EXTRA_PORT = "dev.nickolaj.pocketnix.extra.PORT"
        const val EXTRA_LAN = "dev.nickolaj.pocketnix.extra.LAN"
        const val EXTRA_GUEST = "dev.nickolaj.pocketnix.extra.GUEST"
    }
}
