package dev.nickolaj.pocketnix.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.nickolaj.pocketnix.PocketnixApp

/**
 * Opt-in start on phone boot (Settings). BOOT_COMPLETED arrives after the
 * first unlock, when the disk image in app storage is readable, and may
 * start a foreground service of this type.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val vm = (context.applicationContext as PocketnixApp).vm
        if (!vm.settings.startOnBoot) return
        // Only a guest the app powers boots with the phone; one that can't start yet waits for the user.
        val engine = vm.engine.value
        if (!engine.capabilities.power || engine.requirements(context).any { !it.satisfied }) return
        Log.i("BootReceiver", "starting the VM on boot")
        vm.start()
    }
}
