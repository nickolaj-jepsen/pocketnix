package dev.nickolaj.pocketnix

import android.content.Context
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobStorage
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.Visibility
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.avf.AvfEngine
import dev.nickolaj.pocketnix.engine.qemu.QemuEngine
import dev.nickolaj.pocketnix.engine.qemu.qemuAvailable
import dev.nickolaj.pocketnix.engine.remote.SshKeys
import dev.nickolaj.pocketnix.engine.remote.keystoreSshKeys
import dev.nickolaj.pocketnix.engine.remote.remoteEngine
import dev.nickolaj.pocketnix.host.StorageBalloon

/** The app's explicit list of engines: the local guest's, and what reaches a remote's. */
internal class AppEngines(
    /** What can run the local guest, each outliving a switch; one VM per app. */
    private val locals: List<VmEngine>,
    /** Ids of the engines this phone can run: [dev.nickolaj.pocketnix.core.VisibilityContext.engines]. */
    val available: Set<String>,
    private val debug: Boolean,
    /** The app's own SSH key, for remotes. */
    val sshKeys: SshKeys
) {
    constructor(app: Context, debug: Boolean) : this(
        listOf(AvfEngine(app, StorageBalloon.RESERVE), QemuEngine(app, StorageBalloon.RESERVE)),
        buildSet {
            if (AvfEngine.available(app)) add(AvfEngine.ID)
            if (qemuAvailable(app)) add(QemuEngine.ID)
        },
        debug,
        keystoreSshKeys(app.filesDir)
    )

    /**
     * What runs a local record naming [id]: that engine if it's in [runnable], so a phone with AVF
     * keeps what its record says, else the first that is. With none, the named one
     * ([DEFAULT_LOCAL]'s for an id this build doesn't have), whose requirements say why it can't.
     */
    fun local(id: String, runnable: Set<String> = available): VmEngine {
        val named = locals.firstOrNull { it.id == id } ?: locals.first { it.id == DEFAULT_LOCAL }
        return named.takeIf { it.id in runnable } ?: locals.firstOrNull { it.id in runnable } ?: named
    }

    /** [available], without AVF when [noAvf] ([KnobRegistry.forceNoAvf]). */
    fun runnable(noAvf: Boolean): Set<String> = if (noAvf) available - AvfEngine.ID else available

    fun remote(record: GuestRecord.Remote): VmEngine = remoteEngine(record, debug, sshKeys)

    companion object {
        /** The local record's engine while `guests.json` doesn't name one. */
        const val DEFAULT_LOCAL = AvfEngine.ID
    }
}

/** What the settings call [engineKnob]'s choices. */
internal val ENGINE_LABELS = mapOf(AvfEngine.ID to "AVF", QemuEngine.ID to "QEMU")

/**
 * Which engine runs the local guest, for a debug build on a phone with a choice; with none there's no
 * knob. It's the local record's engine id, whichever guest is active.
 */
internal fun engineKnob(store: GuestStore): Knob<String> = Knob(
    "engine",
    KnobType.ENUM,
    AppEngines.DEFAULT_LOCAL,
    Visibility.When { it.app.debug && AvfEngine.ID in it.engines && QemuEngine.ID in it.engines },
    KnobScope.BEFORE_BOOT,
    perGuest = false,
    values = listOf(AvfEngine.ID, QemuEngine.ID),
    storage = object : KnobStorage<String> {
        override fun read(guest: GuestRecord): String = store.local.engineId

        override fun write(guest: GuestRecord, value: String) = store.put(store.local.copy(engineId = value))
    }
)
