package dev.nickolaj.pocketnix

import android.content.Context
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.avf.AvfEngine
import dev.nickolaj.pocketnix.engine.remote.SshKeys
import dev.nickolaj.pocketnix.engine.remote.keystoreSshKeys
import dev.nickolaj.pocketnix.engine.remote.remoteEngine
import dev.nickolaj.pocketnix.host.StorageBalloon

/** The app's explicit list of engines: the local guest's, and what reaches a remote's. */
internal class AppEngines(
    /** The local guest's engine, which outlives a switch; one VM per app. */
    val local: VmEngine,
    /** Ids of the engines this phone can run: [dev.nickolaj.pocketnix.core.VisibilityContext.engines]. */
    val available: Set<String>,
    private val debug: Boolean,
    /** The app's own SSH key, for remotes. */
    val sshKeys: SshKeys
) {
    constructor(app: Context, debug: Boolean) : this(
        AvfEngine(app, StorageBalloon.RESERVE),
        if (app.packageManager.hasSystemFeature(AvfEngine.SYSTEM_FEATURE)) setOf(AvfEngine.ID) else emptySet(),
        debug,
        keystoreSshKeys(app.filesDir)
    )

    fun remote(record: GuestRecord.Remote): VmEngine = remoteEngine(record, debug, sshKeys)

    companion object {
        /** The local record's engine while `guests.json` doesn't name one. */
        const val DEFAULT_LOCAL = AvfEngine.ID
    }
}
