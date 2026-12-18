package dev.nickolaj.pocketnix.vmproc

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log

/** [HostPort] over [service], whose binding is a [VmHost]. */
internal class AndroidHostPort(private val context: Context, private val service: Class<out Service>) : HostPort {
    private class Connection(private val events: HostPort.Events) : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val host = IVmHost.Stub.asInterface(binder)
            if (host != null) events.onUp(host) else events.onDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) = events.onDown()

        override fun onBindingDied(name: ComponentName?) = events.onDown()

        override fun onNullBinding(name: ComponentName?) = events.onDown()
    }

    private var connection: Connection? = null

    @Synchronized
    override fun bind(events: HostPort.Events) {
        unbind()
        val to = Connection(events)
        connection = to
        val bound = try {
            context.bindService(Intent(context, service), to, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
        } catch (e: Exception) {
            Log.w(TAG, "binding to the VM's process", e)
            false
        }
        if (!bound) events.onDown()
    }

    @Synchronized
    override fun unbind() {
        val from = connection ?: return
        connection = null
        // Also for a binding that was refused, which Android keeps; one it doesn't throws.
        runCatching { context.unbindService(from) }
    }

    private companion object {
        const val TAG = "AndroidHostPort"
    }
}
