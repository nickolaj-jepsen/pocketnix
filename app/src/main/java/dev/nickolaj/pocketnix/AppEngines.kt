package dev.nickolaj.pocketnix

import android.content.Context
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.avf.AvfEngine
import dev.nickolaj.pocketnix.engine.remote.remoteEngine
import dev.nickolaj.pocketnix.host.StorageBalloon

/** The app's explicit list of engines: the local guest's, and what reaches a remote's. */
internal class AppEngines(app: Context, private val debug: Boolean) {
    /** The local guest's engine, which outlives a switch; one VM per app. */
    val local: VmEngine = AvfEngine(app, StorageBalloon.RESERVE)

    fun remote(record: GuestRecord.Remote): VmEngine = remoteEngine(record, debug)

    companion object {
        /** The local record's engine while `guests.json` doesn't name one. */
        const val DEFAULT_LOCAL = AvfEngine.ID
    }
}
