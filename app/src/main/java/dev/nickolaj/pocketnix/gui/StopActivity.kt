package dev.nickolaj.pocketnix.gui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import dev.nickolaj.pocketnix.PocketnixApp
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.core.Helper
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.requireFeature

/** Stops the active guest, asking first while GUI windows are open, since they close with it. */
class StopActivity :
    Activity(),
    Helper {
    private val vm: Vm get() = (applicationContext as PocketnixApp).vm

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val windows = requireFeature<GuiFeature>().backend.windowTitles()
        stopOrAsk(windows, stop = {
            vm.stop()
            finish()
        }) {
            AlertDialog.Builder(this)
                .setMessage(stopQuestion(windows, vm.active.capabilities.value.power, vm.active.guest.value.name))
                .setPositiveButton("Stop") { _, _ -> guard("stop") { vm.stop() } }
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener { finish() }
                .show()
        }
    }

    companion object {
        fun intent(context: Context): Intent = Intent(context, StopActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

/** Runs [stop] at once with no GUI windows open, since nothing closes with the guest but tabs, else [ask] about the open [titles]. */
inline fun stopOrAsk(titles: List<String>, stop: () -> Unit, ask: (List<String>) -> Unit) = if (titles.isEmpty()) stop() else ask(titles)

/**
 * The question before stopping guest [name], naming the open windows [titles]:
 * without [power] over it a stop only disconnects, and it stays up.
 */
fun stopQuestion(titles: List<String>, power: Boolean, name: String): String {
    val what = if (power) "Stop the VM? The guest shuts down and every tab ends." else "Disconnect from $name? It keeps running, and every tab ends."
    return "$what ${closingWindows(titles)}".trim()
}

/** "Its windows close too: A, B." for [titles], or "" with none. */
fun closingWindows(titles: List<String>): String = if (titles.isEmpty()) "" else "Its windows close too: ${titles.joinToString(", ")}."
