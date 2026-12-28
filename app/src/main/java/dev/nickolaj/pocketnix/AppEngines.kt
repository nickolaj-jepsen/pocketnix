package dev.nickolaj.pocketnix

import android.content.Context
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobStorage
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.LinkFailure
import dev.nickolaj.pocketnix.core.Visibility
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.avf.AvfEngine
import dev.nickolaj.pocketnix.engine.disk.DiskLock
import dev.nickolaj.pocketnix.engine.qemu.QemuEngine
import dev.nickolaj.pocketnix.engine.qemu.qemuAvailable
import dev.nickolaj.pocketnix.engine.remote.RemoteDialer
import dev.nickolaj.pocketnix.engine.remote.SshKeys
import dev.nickolaj.pocketnix.engine.remote.keystoreSshKeys
import dev.nickolaj.pocketnix.engine.remote.remoteEngine
import dev.nickolaj.pocketnix.engine.remote.watchDialer
import dev.nickolaj.pocketnix.host.StorageBalloon
import dev.nickolaj.pocketnix.service.VmHostService
import dev.nickolaj.pocketnix.vmproc.AndroidHostPort
import dev.nickolaj.pocketnix.vmproc.HostNoticeParcel
import dev.nickolaj.pocketnix.vmproc.HostedEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/** The app's explicit list of engines: the local guest's, and what reaches a remote's. */
internal class AppEngines(
    /** What can run the local guest, each outliving a switch; one VM per app. */
    private val locals: List<VmEngine>,
    /** Ids of the engines this phone can run: [dev.nickolaj.pocketnix.core.VisibilityContext.engines]. */
    val available: Set<String>,
    private val debug: Boolean,
    /** Each of [locals] with its VM in a process of its own, by the same id. */
    private val hosted: List<HostedEngine> = emptyList(),
    /** Whether the next local VM gets a process of its own ([KnobRegistry.vmProcess]). */
    private val ownProcess: () -> Boolean = { false },
    /** [DiskLock.heldElsewhere]. */
    private val diskHeldElsewhere: () -> String? = { null },
    /** The app's own SSH key, for remotes. */
    val sshKeys: SshKeys
) {
    constructor(app: Context, debug: Boolean) : this(app, debug, localEngines(app))

    private constructor(app: Context, debug: Boolean, locals: List<VmEngine>) : this(
        locals,
        buildSet {
            if (AvfEngine.available(app)) add(AvfEngine.ID)
            if (qemuAvailable(app)) add(QemuEngine.ID)
        },
        debug,
        locals.map { HostedEngine(it, AndroidHostPort(app, VmHostService::class.java)) },
        vmProcessKnob(app, debug),
        { DiskLock.heldElsewhere(app) },
        keystoreSshKeys(app.filesDir)
    )

    /**
     * What runs the local guest, whose record names [id]. An engine whose VM has the disk in another process is that, whatever
     * the record, [runnable] or the knob say: the disk is its until that VM has ended. A process that knows nothing of such a
     * VM yet has [adopt] take it up.
     */
    fun local(id: String, runnable: Set<String> = available, adopt: (HostedEngine) -> Unit = {}): VmEngine {
        // Any other holder's name, or none that can be read, is no engine to reach, and the claim on the disk refuses a start.
        val holder = diskHeldElsewhere()
        hosted.firstOrNull { it.id == holder }?.let { running ->
            // One that was used here is down as far as can be told, though its VM may take a moment more to let go.
            if (hosted.none { it.used }) adopt(running)
            return running
        }
        val engine = choose(id, runnable)
        return hosted.firstOrNull { it.id == engine.id && ownProcess() } ?: engine
    }

    /** Another process has the disk, whether or not it's known for what. */
    fun diskElsewhere(): Boolean = diskHeldElsewhere() != null

    /** How often the process of a local VM ended under it, all in all. */
    val deaths: Flow<Int> = combine(hosted.map { it.deaths }) { it.sum() }

    /** Gives the VM's process its [notice], whichever engine it runs. */
    fun tellHosts(notice: HostNoticeParcel) = hosted.forEach { it.setNotice(notice) }

    /**
     * The engine for a local record naming [id]: that one if it's in [runnable], so a phone with AVF
     * keeps what its record says, else the first that is. With none, the named one
     * ([DEFAULT_LOCAL]'s for an id this build doesn't have), whose requirements say why it can't.
     */
    private fun choose(id: String, runnable: Set<String>): VmEngine {
        val named = locals.firstOrNull { it.id == id } ?: locals.first { it.id == DEFAULT_LOCAL }
        return named.takeIf { it.id in runnable } ?: locals.firstOrNull { it.id in runnable } ?: named
    }

    /** [available], without AVF when [noAvf] ([KnobRegistry.forceNoAvf]). */
    fun runnable(noAvf: Boolean): Set<String> = if (noAvf) available - AvfEngine.ID else available

    fun remote(record: GuestRecord.Remote): VmEngine = remoteEngine(record, debug, sshKeys)

    /** What reaches [record]'s agent for a watch: see [dev.nickolaj.pocketnix.engine.remote.watchDialer]. */
    fun watchDialer(record: GuestRecord.Remote, onDial: (LinkFailure?) -> Unit, onFatal: (LinkFailure) -> Unit): RemoteDialer? = watchDialer(record, debug, sshKeys, onDial, onFatal)

    companion object {
        /** The local record's engine while `guests.json` doesn't name one. */
        const val DEFAULT_LOCAL = AvfEngine.ID

        /** A new set of what can run the local guest: one for the app, and one for a local VM's own process. */
        fun localEngines(app: Context): List<VmEngine> = listOf(AvfEngine(app, StorageBalloon.RESERVE), QemuEngine(app, StorageBalloon.RESERVE))
    }
}

/** Reads [KnobRegistry.vmProcess] afresh at each call. */
internal fun vmProcessKnob(app: Context, debug: Boolean): () -> Boolean {
    val prefs = SharedKnobPrefs(app.getSharedPreferences(Settings.PREFS, Context.MODE_PRIVATE))
    return { prefs.debugSwitch(KnobRegistry.vmProcess, debug) }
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
