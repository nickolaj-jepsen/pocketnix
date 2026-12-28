package dev.nickolaj.pocketnix.forward

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.nickolaj.pocketnix.core.Helper
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.feature.forward.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The ports offered as it opened, with an Allow each. An offer that ends keeps its place, greyed, and a new one waits for
 * the next time: a button that moved under a finger would open another port. Closed without an answer, it leaves them offered.
 */
class OffersActivity :
    Activity(),
    Helper {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val shown = requireFeature<ForwardFeature>().notices.shown
        val offers = shown.value
        if (offers.isEmpty()) {
            Toast.makeText(this, "Those ports aren't open any more.", Toast.LENGTH_LONG).show()
            return finish()
        }
        val dialog = AlertDialog.Builder(this)
            .setView(R.layout.offers)
            .setNegativeButton(OfferNotifications.NOT_NOW) { _, _ -> dismissOffers(offers.map { it.guest.id to it.port }) }
            .setOnDismissListener { finish() }
            .create()
        dialog.show()
        val list = dialog.findViewById<LinearLayout>(R.id.offers)
        val rows = offers.map { o -> layoutInflater.cloneInContext(dialog.context).inflate(R.layout.offer, list, false).also(list::addView).also { bind(it, o) } }
        scope.launch {
            shown.collect { now ->
                val left = offers.map { o -> now.find { it.isOf(o.guest.id, o.port) } }
                rows.zip(left).forEach { (row, o) -> if (o != null) bind(row, o) else row.findViewById<Button>(R.id.offer_allow).isEnabled = false }
                if (left.all { it == null }) dialog.dismiss()
            }
        }
    }

    /** Shows [offer] in [row], which keeps the last one there: that names the phone port an Allow opened. */
    private fun bind(row: View, offer: PortOffer) {
        row.findViewById<TextView>(R.id.offer_title).text = offer.title
        row.findViewById<TextView>(R.id.offer_text).text = offer.text
        row.findViewById<Button>(R.id.offer_allow).apply {
            text = offer.allow
            visibility = if (offer.allow == null) View.GONE else View.VISIBLE
            isEnabled = true
            setOnClickListener { allowOffer(offer.guest.id, offer.port, offer.lan) }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    internal companion object {
        fun intent(context: Context): Intent = Intent(context, OffersActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
