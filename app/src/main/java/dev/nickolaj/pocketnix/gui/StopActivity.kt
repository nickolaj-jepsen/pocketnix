package dev.nickolaj.pocketnix.gui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import dev.nickolaj.pocketnix.PocketnixApp
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Helper
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.guestUri

/** Stops the guest its [intent] names, asking [Vm.stopQuestion] first, if there is one. */
class StopActivity :
    Activity(),
    Helper {
    private val vm: Vm get() = (applicationContext as PocketnixApp).vm

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val guest = intent.data?.schemeSpecificPart ?: return finish()
        val question = vm.stopQuestion(guest)
        val step = stopStep(question != null, recreated = savedInstanceState != null)
        if (step != StopStep.ASK) {
            if (step == StopStep.STOP) vm.stopGuest(guest)
            finish()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(question?.title)
            .setMessage(question?.text)
            .setPositiveButton(if (guest == GuestRecord.LOCAL_ID) "Stop" else "Disconnect") { _, _ -> guard("stop") { vm.stopGuest(guest) } }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { finish() }
            .show()
    }

    companion object {
        fun intent(context: Context, guest: String): Intent = Intent(context, StopActivity::class.java).setData(guestUri(guest)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

internal enum class StopStep { ASK, STOP, LEAVE }

/**
 * What a [StopActivity] does, which [asks] or has nothing to ask. One that Android [recreated], as for a rotation, had
 * asked and got no answer: with nothing left to lose it still doesn't stop unasked.
 */
internal fun stopStep(asks: Boolean, recreated: Boolean): StopStep = when {
    asks -> StopStep.ASK
    recreated -> StopStep.LEAVE
    else -> StopStep.STOP
}

/** What a person is asked before something ends: the act, and what it takes along. */
data class Question(val title: String, val text: String)

/**
 * What to ask before stopping guest [name], or null to stop it at once, with none of its windows open ([titles]) and no
 * terminal running ([terminals]). Without [power] over it a stop only disconnects, and it stays up; what runs in its
 * terminals goes on too where its agent is known to keep them ([keepsTerminals]).
 */
fun stopQuestion(titles: List<String>, terminals: Boolean, power: Boolean, keepsTerminals: Boolean, name: String): Question? {
    if (titles.isEmpty() && !terminals) return null
    if (power) return Question("Stop $name?", "It shuts down. ${everythingEnds(titles)}")
    val what = when {
        !terminals -> "It keeps running. ${closingWindows(titles)}"
        keepsTerminals -> "It keeps running, and so does what runs in its terminals. ${closingWindows(titles)}"
        else -> "It keeps running. ${everythingEnds(titles)}"
    }
    return Question("Disconnect from $name?", what.trim())
}

/** What ends with a guest that has windows [titles]. */
fun everythingEnds(titles: List<String>): String = "Every terminal ends. ${closingWindows(titles)}".trim()

/** "Its windows close: A, B." for [titles], or "" with none. */
fun closingWindows(titles: List<String>): String = if (titles.isEmpty()) "" else "Its windows close: ${titles.joinToString(", ")}."
