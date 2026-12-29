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
import dev.nickolaj.pocketnix.core.R as CoreR
import dev.nickolaj.pocketnix.core.featureHost
import dev.nickolaj.pocketnix.core.featureOf
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.feature.forward.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Shows every guest's offers in one notification: a desktop has dozens. Its answers go through [ForwardOfferReceiver], a tap opens [OffersActivity]. */
class OfferNotifications(private val context: Context) : OfferNotices {
    // Null only in JVM tests, which build the real features.
    private val manager: NotificationManager? = context.getSystemService(NotificationManager::class.java)

    private val _shown = MutableStateFlow<List<PortOffer>>(emptyList())
    override val shown: StateFlow<List<PortOffer>> = _shown.asStateFlow()

    // Android didn't show the last offers, and won't by itself once it may.
    private var hidden = false

    init {
        manager?.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.forward_offers_channel), NotificationManager.IMPORTANCE_DEFAULT))
        // Offers are this process's: one that outlived a crash (and the VM) can't be answered.
        guard("withdrawing stale offers") { manager?.activeNotifications?.filter { it.tag?.startsWith(TAG) == true }?.forEach { manager.cancel(it.tag, it.id) } }
    }

    override fun post(offers: List<PortOffer>) {
        val before = _shown.value
        fun List<PortOffer>.has(o: PortOffer) = any { it.isOf(o.guest.id, o.port) }
        _shown.value = before.filterNot(offers::has) + offers
        show(alert = !offers.all(before::has))
    }

    override fun cancel(guest: String, ports: Collection<Int>) {
        val before = _shown.value
        _shown.value = before.filterNot { it.guest.id == guest && it.port in ports }
        if (_shown.value.size != before.size) show(alert = false)
    }

    /** The app is in front again: offers that Android wouldn't show go up if it shows them by now. */
    fun lookAgain() {
        if (hidden) show(alert = false)
    }

    private fun shows(manager: NotificationManager) = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
        manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE

    private fun show(alert: Boolean) {
        val manager = manager ?: return
        val offers = shown.value
        hidden = offers.isNotEmpty() && !shows(manager)
        if (offers.isEmpty()) return manager.cancel(TAG, ID)
        if (hidden) return
        val notice = offerNotice(offers)
        val open = PendingIntent.getActivity(context, 0, OffersActivity.intent(context), PendingIntent.FLAG_IMMUTABLE)
        val dismiss = ForwardOfferReceiver.dismiss(context, offers)
        val b = Notification.Builder(context, CHANNEL)
            .setSmallIcon(CoreR.drawable.ic_pocketnix)
            .setContentTitle(notice.title)
            .setContentText(notice.text)
            .setStyle(Notification.BigTextStyle().bigText(notice.text))
            .setContentIntent(open)
            .setDeleteIntent(dismiss)
            .setOnlyAlertOnce(!alert)
        if (notice.allow != null) {
            b.addAction(Notification.Action.Builder(null, notice.allow.allow, ForwardOfferReceiver.allow(context, notice.allow)).build())
        } else if (offers.size > 1) {
            b.addAction(Notification.Action.Builder(null, "Choose", open).build())
        }
        b.addAction(Notification.Action.Builder(null, NOT_NOW, dismiss).build())
        manager.notify(TAG, ID, b.build())
    }

    internal companion object {
        // Tagged, so that its id doesn't collide with the app's other notifications.
        private const val TAG = "forward-offer"
        private const val ID = 1
        private const val CHANNEL = "forward-offers"

        /** Hides the offers until their guests start again. */
        const val NOT_NOW = "Not now"
    }
}

/** The notification's answers, a swipe among them; not exported, only its own PendingIntents reach it. */
class ForwardOfferReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = guard("forward offer ${intent.action}") {
        val offers = intent.getStringArrayExtra(EXTRA_GUESTS).orEmpty().zip(intent.getIntArrayExtra(EXTRA_PORTS)?.toList().orEmpty())
        when (intent.action) {
            ACTION_ALLOW -> offers.singleOrNull()?.let { (guest, port) -> context.allowOffer(guest, port, intent.getBooleanExtra(EXTRA_LAN, false)) }
            ACTION_DISMISS -> context.dismissOffers(offers)
        }
    }

    internal companion object {
        private const val ACTION_ALLOW = "dev.nickolaj.pocketnix.action.FORWARD_OFFER_ALLOW"
        private const val ACTION_DISMISS = "dev.nickolaj.pocketnix.action.FORWARD_OFFER_DISMISS"
        private const val EXTRA_GUESTS = "dev.nickolaj.pocketnix.extra.GUESTS"
        private const val EXTRA_PORTS = "dev.nickolaj.pocketnix.extra.PORTS"
        private const val EXTRA_LAN = "dev.nickolaj.pocketnix.extra.LAN"

        // PendingIntents differ by data, not extras: a button still on screen never answers for an offer that changed since.
        fun allow(context: Context, offer: PortOffer): PendingIntent = answer(context, ACTION_ALLOW, listOf(offer), Uri.fromParts("pocketnix-offer", "${offer.port}/${offer.lan}", offer.guest.id))

        /** Answers all of [offers] with Not now. */
        fun dismiss(context: Context, offers: List<PortOffer>): PendingIntent = answer(context, ACTION_DISMISS, offers, null)

        private fun answer(context: Context, action: String, offers: List<PortOffer>, data: Uri?): PendingIntent {
            val i = Intent(context, ForwardOfferReceiver::class.java)
                .setAction(action)
                .setData(data)
                .putExtra(EXTRA_GUESTS, offers.map { it.guest.id }.toTypedArray())
                .putExtra(EXTRA_PORTS, offers.map { it.port }.toIntArray())
                .putExtra(EXTRA_LAN, offers.any { it.lan })
            return PendingIntent.getBroadcast(context, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
    }
}

/** Allows [guest]'s offer of [port], whose notice said [lan]. */
internal fun Context.allowOffer(guest: String, port: Int, lan: Boolean) {
    featureHost.featureOf<ForwardFeature>(guest)?.answerOfferLater(port, allow = true, shownLan = lan, guest = guest)
}

/** Hides [offers], a guest's id and port each, until their guests start again. */
internal fun Context.dismissOffers(offers: List<Pair<String, Int>>) {
    for ((guest, ports) in offers.groupBy({ it.first }, { it.second })) {
        val feature = featureHost.featureOf<ForwardFeature>(guest) ?: continue
        // At once: Android drops updates that come one for each port.
        feature.notices.cancel(guest, ports)
        ports.forEach { feature.answerOfferLater(it, allow = false, guest = guest) }
    }
}
