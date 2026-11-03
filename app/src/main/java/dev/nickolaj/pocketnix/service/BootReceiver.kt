package dev.nickolaj.pocketnix.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.nickolaj.pocketnix.PocketnixApp

/**
 * Opt-in start on phone boot (Settings). BOOT_COMPLETED arrives after the
 * first unlock, when the disk image in app storage is readable, and may
 * start a foreground service of this type. Only the local VM boots with the
 * phone, whichever guest is active.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if ((context.applicationContext as PocketnixApp).vm.active.startOnPhoneBoot(context)) Log.i("BootReceiver", "starting the VM on boot")
    }
}
