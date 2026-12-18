package dev.nickolaj.pocketnix

import android.util.Log
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.Features
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.HostKeyChecking
import dev.nickolaj.pocketnix.core.HostKeyRefusal
import dev.nickolaj.pocketnix.core.RemoteLinkStatus
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What the app reaches the active guest through: its [engine], and the [record] that was made for, which a saved edit
 * changes only at the next start.
 */
data class Connection(val record: GuestRecord, val engine: VmEngine) {
    val capabilities: EngineCapabilities = engine.capabilities
}

/**
 * Which of [store]'s guests the app is on, and starting, stopping, switching
 * and removing them. Every member but the flows runs on [scope]'s dispatcher,
 * the main thread in the app.
 *
 * The local VM ([local]) runs on its own while another guest is active: a
 * switch or a remote's stop only closes the app's streams, and a reboot in it
 * reads the local guest's settings whichever guest is active. A remote's
 * engine lives only while its guest is active.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ActiveGuest(
    private val store: GuestStore,
    /** What runs the phone's VM, by the local record's engine id. */
    private val localEngine: (String) -> VmEngine,
    private val remoteEngine: (GuestRecord.Remote) -> VmEngine,
    private val settings: Settings,
    private val console: ConsoleLog,
    private val control: ControlChannel,
    private val scope: CoroutineScope,
    private val debug: Boolean,
    /** The host of the features: built on these flows, so reached late. */
    private val features: () -> Features,
    private val data: GuestData,
    /** Starts what keeps the guests that are up alive: the app's process, or the local VM's own. */
    private val keepAlive: () -> Unit,
    /** Why a switch must wait now, or null. */
    private val blocker: () -> String? = { null },
    /** Before the local VM boots, with the memory it will have and what its engine holds beside that. */
    private val beforeLocalBoot: (memoryMb: Int, besideRamMib: Int) -> Unit = { _, _ -> },
    /** Someone is looking at the app, so a remote's link is worth asking after often. */
    private val appVisible: () -> Boolean = { false }
) {
    private val localSettings = settings.of(store.local)
    private val _local = MutableStateFlow(localEngine(store.local.engineId))

    /**
     * The phone's VM: one per app, whichever guest is active. The record's
     * engine, but for one still up, which a changed record doesn't stop.
     */
    val local: VmEngine
        get() {
            if (!_local.value.state.value.up()) _local.value = localEngine(store.local.engineId)
            return _local.value
        }

    /** [local]'s state. */
    val localState: StateFlow<VmState> = _local.flatMapLatest { it.state }.stateIn(scope, SharingStarted.Eagerly, _local.value.state.value)

    /** [local] runs in a process of its own ([VmEngine.ownProcess]). */
    val localOwnProcess: StateFlow<Boolean> = _local.view { it.ownProcess }

    /** The local guest's settings, whichever guest is active. */
    val forLocal: Settings get() = localSettings

    /** The active guest's record, as saved; the settings go by it too. */
    val guest: StateFlow<GuestRecord> get() = store.active

    val guests: StateFlow<List<GuestRecord>> get() = store.guests

    private val _connection = MutableStateFlow(connectionTo(guest.value))

    /** What the app reaches [guest] through. */
    val connection: StateFlow<Connection> = _connection.asStateFlow()

    /** [connection]'s engine. */
    val engine: StateFlow<VmEngine> = connection.view { it.engine }

    /** [connection]'s capabilities. */
    val capabilities: StateFlow<EngineCapabilities> = connection.view { it.capabilities }

    /** The active engine's state. */
    val state: StateFlow<VmState> = engine.flatMapLatest { it.state }.stateIn(scope, SharingStarted.Eagerly, engine.value.state.value)

    /** The active guest's host key awaiting the user's word: [pinHostKey], or leave it refused. */
    val refusedHostKey: StateFlow<HostKeyRefusal?> = engine
        .flatMapLatest { (it as? HostKeyChecking)?.refusedHostKey ?: flowOf(null) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    /** Why the active guest's last dial failed, where its engine can say. */
    val dialFailure: StateFlow<String?> = engine
        .flatMapLatest { (it as? RemoteLinkStatus)?.dialFailure ?: flowOf(null) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    /** The active guest's machine refused the app's own key. */
    val keyRefused: StateFlow<Boolean> = engine
        .flatMapLatest { (it as? RemoteLinkStatus)?.keyRefused ?: flowOf(false) }
        .stateIn(scope, SharingStarted.Eagerly, false)

    private val _stopping = MutableStateFlow(false)
    val stopping: StateFlow<Boolean> = _stopping.asStateFlow()

    private val _removeFailed = MutableStateFlow<GuestRecord.Remote?>(null)

    /** The remote the last [remove] couldn't finish, which it may have left half done; null after one that did. */
    val removeFailed: StateFlow<GuestRecord.Remote?> = _removeFailed.asStateFlow()

    init {
        scope.launch {
            engine.flatMapLatest { e -> e.state.map { e to it } }.collect { (e, s) ->
                // A switch may overtake its old engine's last state on its way here.
                if (e === engine.value) control.follow(s, e.dialer, boots = e.capabilities.power) { !e.capabilities.power && appVisible() }
            }
        }
        scope.launch {
            // On the thread that switches guests, which drops the link first: an Up seen here is the active guest's.
            control.link.filterIsInstance<ControlChannel.Link.Up>().collect { up ->
                settings.agentSeen(up.features)
                localSettings.reread()
            }
        }
    }

    private fun connectionTo(g: GuestRecord) = Connection(
        g,
        when (g) {
            is GuestRecord.Local -> local
            is GuestRecord.Remote -> remoteEngine(g)
        }
    )

    private fun reconnect() {
        _connection.value = connectionTo(guest.value)
    }

    /**
     * The one place the active record changes, by [change]: the settings' flows go by the new one before anything hears of
     * its connection. The same guest's engine is kept while it's up, until its next start.
     *
     * @return [change]'s answer; false is a change refused, after which all is as it was
     */
    private fun changeRecord(change: () -> Boolean): Boolean {
        val old = guest.value.id
        if (!change()) return false
        settings.reread()
        if (guest.value.id != old || !engine.value.state.value.up()) reconnect()
        return true
    }

    /** What the phone can run changed, so the local guest's engine may have: a local guest takes it now, unless its engine is up. */
    fun followLocalEngine() {
        if (guest.value is GuestRecord.Local && !engine.value.state.value.up()) reconnect()
    }

    /** Whether the local VM runs behind another active guest or as the active one. */
    fun anyUp(): Boolean = local.state.value.up() || engine.value.state.value.up()

    /** Why a switch can't happen now, or null. */
    fun switchBlocked(): String? = blocker()

    /**
     * Makes guest [id] active. The old guest's tabs and windows end; a local VM
     * keeps running, and is reconnected to at once if it's the one this goes to;
     * a remote connects. A stop in progress finishes first.
     *
     * @return false when there is no such guest, or [switchBlocked] says so
     */
    fun activate(id: String): Boolean {
        val to = store.find(id) ?: return false
        if (blocker() != null) {
            Log.w(TAG, "not switching to $id: ${blocker()}")
            return false
        }
        if (_stopping.value) {
            scope.launch {
                _stopping.first { !it }
                activate(id)
            }
            return true
        }
        if (to.id != guest.value.id) switchTo(to)
        if (to is GuestRecord.Remote) start()
        return true
    }

    private fun switchTo(to: GuestRecord) {
        val old = engine.value
        // A remote is nothing but the app's link to it; the local VM stays up.
        if (old !== local) old.forceStop()
        features().switchGuest {
            control.stop()
            control.clear()
            changeRecord { store.activate(to.id) }
            to
        }
    }

    /** `ControlActivity`'s `tcp` extra, debug builds only: `host:port` activates that agent's record, made if need be, and `""` the local guest; anything else, an absent extra included, does nothing. */
    fun tcpExtra(raw: Any?) {
        if (!debug) return
        val address = raw as? String ?: return
        if (address.isEmpty()) {
            activate(GuestRecord.LOCAL_ID)
            return
        }
        val record = store.tcp(address)
        if (record == null) Log.w(TAG, "no agent address in '$address'") else activate(record.id)
    }

    /**
     * `ControlActivity`'s DEBUG_ADD_REMOTE, debug builds only: activates the ssh
     * machine `[user]@[host]:[port]`, its record made if need be. With [trust], a
     * first host key is pinned unasked; a key that isn't its pin still waits for the user.
     *
     * @return its record, null when those name none or this isn't a debug build
     */
    fun debugAddRemote(host: String, port: Int, user: String, trust: Boolean): GuestRecord.Remote? {
        if (!debug) return null
        val record = store.ssh(host, port, user) ?: return null
        if (trust) {
            scope.launch {
                val refusal = withTimeoutOrNull(TRUST_WAIT_MS) { refusedHostKey.filterNotNull().first { it.guest == record.id } }
                if (refusal != null && refusal.pinned == null) pinHostKey(refusal)
            }
        }
        activate(record.id)
        return record
    }

    /**
     * Boots or connects the active guest; a stop in progress finishes first,
     * and one that's up is left alone.
     */
    fun start(prepare: (VmEngine) -> Unit = {}) {
        if (_stopping.value) {
            scope.launch {
                _stopping.first { !it }
                start(prepare)
            }
            return
        }
        val e = engine.value
        if (e.state.value.up()) return
        // An edit made while it was connected, or a change to what runs the local guest.
        if (guest.value != connection.value.record || (guest.value is GuestRecord.Local && e !== local)) reconnect()
        val now = engine.value
        prepare(now)
        boot(now)
    }

    private fun boot(e: VmEngine) {
        if (e === local) {
            beforeLocalBoot(localSettings.memoryMb, e.memoryBesideRamMib)
            e.start(localSettings::vm, console)
        } else {
            e.start(settings::vm, console)
        }
        // After the engine claims Starting, so the service never starts into a Stopped state and quits.
        keepAlive()
    }

    /**
     * Starts the local VM and nothing else, whichever guest is active.
     *
     * @return false when it's up already
     */
    fun startLocal(): Boolean {
        if (!local.capabilities.power || local.state.value.up()) return false
        // What runs it may be another since, and the app follows the engine it's connected to.
        if (engine.value !== local) followLocalEngine()
        boot(local)
        return true
    }

    /**
     * Stops the active guest and no other: gracefully where the app has power
     * over it, a hard stop following if it can't or doesn't in time; a remote
     * just disconnects, its machine and a local VM behind it staying up.
     */
    fun stop() {
        if (_stopping.value) return
        _stopping.value = true
        scope.launch {
            try {
                val e = engine.value
                powerDown(e) { askPoweroff(e) }
            } finally {
                _stopping.value = false
            }
        }
    }

    /**
     * Ends [e]'s guest: [ask] has its agent power it off, or says with false that it can't, and what isn't down in time is
     * stopped hard. A remote's has no poweroff to ask for, so it just disconnects. Returns with the guest down, or told to be.
     */
    private suspend fun powerDown(e: VmEngine, ask: suspend () -> Boolean) {
        if (ask()) {
            val down = withTimeoutOrNull(GRACEFUL_STOP_MS) { e.state.first { !it.up() } }
            if (down == null) {
                Log.w(TAG, "guest still running ${GRACEFUL_STOP_MS / 1000}s after poweroff; stopping it hard")
                e.forceStop()
            }
        } else if (e.state.value.up()) {
            // A guest gone before its answer arrived fails the request, and needs nothing more.
            e.forceStop()
        }
    }

    /** [powerDown]'s ask of the active guest, which runs on [e]. */
    private suspend fun askPoweroff(e: VmEngine): Boolean {
        if (!e.capabilities.power) return false
        if (e.ownProcess) {
            // Its VM may be one this process has only just found running, and its agent about to be reached.
            withTimeoutOrNull(REACH_MS) { combine(control.link, e.state) { link, s -> link != ControlChannel.Link.Down || !s.up() }.first { it } }
        }
        return control.link.value is ControlChannel.Link.Up && control.request(Wire.TYPE_POWEROFF)
    }

    /** Stops the active guest at once (its agent may be what's broken), then runs [then]. */
    fun forceStop(then: () -> Unit) {
        scope.launch {
            val e = engine.value
            if (e.state.value.up()) {
                e.forceStop()
                e.state.first { !it.up() }
            }
            then()
        }
    }

    /** Stores an edit of [record], whose pin stays the store's; a connected remote takes it at its next start. */
    fun edit(record: GuestRecord) {
        if (record.id != guest.value.id) return store.edit(record)
        changeRecord {
            store.edit(record)
            true
        }
    }

    /**
     * The user confirmed [refusal]'s key: pins exactly that fingerprint, so a key
     * swapped again since is refused again, and connects if it's the active guest.
     *
     * @return false when the guest is gone, or its pin or address isn't what [refusal] was shown against
     */
    fun pinHostKey(refusal: HostKeyRefusal): Boolean {
        if (refusal.guest != guest.value.id) return store.pinHostKey(refusal)
        if (!changeRecord { store.pinHostKey(refusal) }) return false
        start()
        return true
    }

    /** The ssh guest with [record]'s address, or else [record], added under an id no guest has. */
    fun addMachine(record: GuestRecord.Remote): GuestRecord.Remote = store.addSsh(record)

    /** Adds [record] and returns it, under an id no guest has. */
    fun add(record: GuestRecord.Remote): GuestRecord.Remote = record.copy(id = store.unusedId(record.id)).also(store::put)

    /**
     * Removes remote [id] with its preferences and files; the active one goes
     * after a switch to the local guest, which isn't booted for it. An
     * interrupted remove leaves the record, to run again. One that fails says so
     * in [removeFailed].
     *
     * @return false for the local guest, an id it doesn't know, a switch that must wait or files that wouldn't go
     */
    fun remove(id: String): Boolean {
        val g = store.find(id) as? GuestRecord.Remote ?: return false
        val done = removeRemote(g)
        _removeFailed.value = g.takeUnless { done }
        return done
    }

    private fun removeRemote(g: GuestRecord.Remote): Boolean {
        val id = g.id
        if (guest.value.id == id && !activate(GuestRecord.LOCAL_ID)) return false
        if (guest.value.id == id) {
            // A stop in progress finishes first.
            scope.launch {
                _stopping.first { !it }
                remove(id)
            }
            return true
        }
        data.delete(g)
        if (!store.deleteFiles(id)) return false
        store.remove(id)
        settings.forget(g)
        features().guestRemoved(g)
        return true
    }

    private companion object {
        const val TAG = "ActiveGuest"
        const val GRACEFUL_STOP_MS = 30_000L

        /** How long a stop waits for the agent of a VM that was found running. */
        const val REACH_MS = 5_000L

        // A first connection, with sshj's connect timeout to spare.
        const val TRUST_WAIT_MS = 60_000L
    }
}

/** [get] of this state, read through it: a change is there at once, where a collector's copy would come a moment late. */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private fun <T, R> StateFlow<T>.view(get: (T) -> R): StateFlow<R> {
    val of = this
    return object : StateFlow<R> {
        override val value: R get() = get(of.value)
        override val replayCache: List<R> get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<R>): Nothing {
            of.map(get).distinctUntilChanged().collect(collector)
            error("a state ended")
        }
    }
}

/** What a guest keeps in the app's preferences and permissions, beside its files. */
interface GuestData {
    /** Deletes [guest]'s preference files and what only it holds of the app's permissions. */
    fun delete(guest: GuestRecord.Remote)
}
