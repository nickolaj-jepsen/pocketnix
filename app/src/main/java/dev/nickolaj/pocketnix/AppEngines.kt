package dev.nickolaj.pocketnix

import android.content.Context
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.avf.AvfEngine
import dev.nickolaj.pocketnix.engine.remote.TcpEngine
import dev.nickolaj.pocketnix.host.StorageBalloon

/** The app's explicit list of engines, and which of them [settings] choose. */
internal class AppEngines(app: Context, private val settings: Settings) {
    private val avf by lazy { AvfEngine(app, StorageBalloon.RESERVE) }

    /** The engine the settings choose now. */
    fun picked(): VmEngine = if (settings.tcpBackend) {
        val (host, port) = settings.tcpAddress.split(":").let { it[0] to (it.getOrNull(1)?.toIntOrNull() ?: 9100) }
        TcpEngine(host, port)
    } else {
        avf
    }

    companion object {
        // Settings' guest: knob values and the active guest are the local one's.
        val LOCAL_GUEST = GuestRecord.Local("This phone", AvfEngine.ID)
    }
}
