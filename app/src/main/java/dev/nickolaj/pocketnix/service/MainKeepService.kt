package dev.nickolaj.pocketnix.service

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import dev.nickolaj.pocketnix.PocketnixApp
import dev.nickolaj.pocketnix.core.guard

/**
 * What [VmHostService] binds to in the app's main process while its VM is up. The binding is all there is to it: it keeps
 * this process as important as the VM's, and has Android start it again after a crash.
 */
class MainKeepService : Service() {
    override fun onCreate() {
        super.onCreate()
        // A process that starts for this finds the VM running, and takes it up as it makes its own.
        guard("finding the VM") { (application as PocketnixApp).vm }
    }

    override fun onBind(intent: Intent?): IBinder = Binder()
}
