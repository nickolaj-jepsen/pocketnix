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
import dev.nickolaj.pocketnix.engine.disk.DiskBusy
import dev.nickolaj.pocketnix.engine.disk.DiskClaim
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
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
import kotlinx.coroutines.withContext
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
 * engine lives only while its guest is active; one that's off may be watched,
 * without an engine ([Watches]).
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
    private val appVisible: () -> Boolean = { false },
    /** The local VM's disk, for [holdDisk]. */
    private val disk: DiskClaim = DiskClaim.None,
    /** How long [holdDisk] waits for the claim, which a VM's engine keeps until its VM is known to have ended. */
    private val diskFreeWaitMs: Long = DISK_FREE_WAIT_MS,
    /** Whether the local VM may boot from its disk as it is; whoever answers no says why itself. */
    private val mayBoot: () -> Boolean = { true },
    /** Last chance to see local tabs and windows before a switch detaches them. */
    private val leavingLocal: () -> Unit = {},
    /** Keep remote connections warm across switches so multiple hosts run concurrently. */
    private val keepSessions: Boolean = false,
    /** Called after a remote guest is removed, in addition to [features]. */
    private val onGuestRemoved: (GuestRecord.Remote) -> Unit = {},
    /** Control channel of guest [id], for graceful poweroff when [keepSessions] is true. */
    private val controlOf: (String) -> ControlChannel = { control },
    /** Called synchronously right after [store.activate] switches focus when [keepSessions] is true. */
    private val onActiveChanged: (GuestRecord) -> Unit = {}
) {
    private val localSettings = settings.of(store.local)
    private val _local = MutableStateFlow(localEngine(store.local.engineId))

    // Live remote connections kept across switches when [keepSessions] is true.
    private val remotes = LinkedHashMap<String, Connection>()
    private val remoteFlows = HashMap<String, MutableStateFlow<VmEngine>>()
    private val remoteWatchers = HashMap<String, kotlinx.coroutines.Job>()
    private val _upGuests = MutableStateFlow<Set<String>>(emptySet())

    /** Every guest id whose engine is currently up (local and any connected remotes). */
    val upGuests: StateFlow<Set<String>> = _upGuests.asStateFlow()

    /** Per-guest stopping flags, for simultaneous multi-host control. */
    private val stoppingIds = MutableStateFlow<Set<String>>(emptySet())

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

    private val _diskHeld = MutableStateFlow(false)

    /** [holdDisk] is under way: the local VM is down or on its way there, and starts wait. */
    val diskHeld: StateFlow<Boolean> = _diskHeld.asStateFlow()

    /** The start that [holdDisk] ends with, by what it prepares; null leaves the VM off. */
    private var afterHold: ((VmEngine) -> Unit)? = null

    /** [stopLocal] is taking the local VM down; [_stopping] says so too while that's the active guest. */
    private val localStopping = MutableStateFlow(false)

    private val _localBoots = MutableStateFlow(0)

    /** How often the local VM was started here: another count is another VM than before, though it was up both times. */
    val localBoots: StateFlow<Int> = _localBoots.asStateFlow()

    private val _removeFailed = MutableStateFlow<GuestRecord.Remote?>(null)

    /** The remote the last [remove] couldn't finish, which it may have left half done; null after one that did. */
    val removeFailed: StateFlow<GuestRecord.Remote?> = _removeFailed.asStateFlow()

    init {
        scope.launch {
            localState.collect { refreshUpGuests() }
        }
        if (!keepSessions) {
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
                }
            }
        }
    }

    private fun refreshUpGuests() {
        val up = buildSet {
            if (_local.value.state.value.up()) add(GuestRecord.LOCAL_ID)
            for ((id, conn) in remotes) if (conn.engine.state.value.up()) add(id)
            val activeConn = _connection.value
            if (activeConn.engine.state.value.up()) add(activeConn.record.id)
        }
        _upGuests.value = up
    }

    private fun watchRemote(id: String, engine: VmEngine) {
        remoteWatchers.remove(id)?.cancel()
        remoteWatchers[id] = scope.launch {
            engine.state.collect { refreshUpGuests() }
        }
    }

    /** The engine flow for guest [id], creating a stopped engine if none exists yet. */
    fun engineFlow(id: String): StateFlow<VmEngine> {
        if (id == GuestRecord.LOCAL_ID) return _local
        return remoteFlows.getOrPut(id) {
            val g = store.find(id) as? GuestRecord.Remote
            val conn = remotes[id] ?: g?.let { makeRemoteConnection(it) }
            MutableStateFlow(conn?.engine ?: _connection.value.engine)
        }
    }

    /** The current [Connection] for guest [id], or null if [id] isn't in [store]. */
    fun connectionOf(id: String): Connection? {
        val g = store.find(id) ?: return null
        if (g is GuestRecord.Local) return Connection(g, local)
        val existing = remotes[id]
        if (existing != null && (existing.engine.state.value.up() || existing.record == g)) return existing
        return connectionTo(g)
    }

    /** Whether guest [id] is currently stopping. */
    fun stoppingOf(id: String): StateFlow<Boolean> = combine(stoppingIds, _stopping, guest, localStopping) { ids, activeStop, cur, locStop ->
        id in ids || (id == cur.id && activeStop) || (id == GuestRecord.LOCAL_ID && locStop)
    }.stateIn(scope, SharingStarted.Eagerly, id in stoppingIds.value)

    private fun makeRemoteConnection(g: GuestRecord.Remote): Connection {
        val conn = Connection(g, remoteEngine(g))
        if (keepSessions) {
            remotes[g.id] = conn
            remoteFlows.getOrPut(g.id) { MutableStateFlow(conn.engine) }.value = conn.engine
            watchRemote(g.id, conn.engine)
        }
        return conn
    }

    private fun connectionTo(g: GuestRecord): Connection = when (g) {
        is GuestRecord.Local -> Connection(g, local)

        is GuestRecord.Remote -> {
            val existing = if (keepSessions) remotes[g.id] else null
            if (existing != null && (existing.engine.state.value.up() || existing.record == g)) {
                existing
            } else {
                makeRemoteConnection(g)
            }
        }
    }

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

    /** Whether the local VM or any connected remote runs. */
    fun anyUp(): Boolean = local.state.value.up() || engine.value.state.value.up() || remotes.values.any { it.engine.state.value.up() }

    /** Why a switch can't happen now, or null. */
    fun switchBlocked(): String? = if (_diskHeld.value) "The VM's disk is busy; switch hosts when it's done." else blocker()

    /**
     * Makes guest [id] active. The old guest's tabs and windows end; a local VM
     * keeps running, and is reconnected to at once if it's the one this goes to;
     * a remote connects, unless [connect] is false: that only looks at it. A stop in progress finishes first.
     *
     * @return false when there is no such guest, or [switchBlocked] says so
     */
    fun activate(id: String, connect: Boolean = true): Boolean {
        val to = store.find(id) ?: return false
        switchBlocked()?.let {
            Log.w(TAG, "not switching to $id: $it")
            return false
        }
        if (_stopping.value) {
            scope.launch {
                _stopping.first { !it }
                activate(id, connect)
            }
            return true
        }
        if (to.id != guest.value.id) switchTo(to)
        if (connect && to is GuestRecord.Remote) start()
        return true
    }

    private fun switchTo(to: GuestRecord) {
        if (guest.value is GuestRecord.Local) leavingLocal()
        if (keepSessions) {
            changeRecord { store.activate(to.id) }
            onActiveChanged(guest.value)
            _stopping.value = to.id in stoppingIds.value || (to is GuestRecord.Local && localStopping.value)
            refreshUpGuests()
            return
        }
        val old = engine.value
        // A remote is nothing but the app's link to it; the local VM stays up.
        if (old !== local) old.forceStop()
        features().switchGuest {
            control.stop()
            control.clear()
            changeRecord { store.activate(to.id) }
            // The active guest is now the one on its way down, so a start waits for that.
            if (to is GuestRecord.Local && localStopping.value) _stopping.value = true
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
     * Boots or connects the active guest; a stop in progress finishes first, as does [holdDisk] of the local VM,
     * and one that's up is left alone.
     */
    fun start(prepare: (VmEngine) -> Unit = {}) {
        if (guest.value is GuestRecord.Local) {
            startLocal(prepare)
            return
        }
        if (_stopping.value) {
            scope.launch {
                _stopping.first { !it }
                start(prepare)
            }
            return
        }
        if (engine.value.state.value.up()) return
        // An edit made while it was connected.
        if (guest.value != connection.value.record) reconnect()
        val now = engine.value
        prepare(now)
        boot(now)
    }

    /** Boots or connects guest [id], whether focused or not. */
    fun start(id: String, prepare: (VmEngine) -> Unit = {}) {
        if (id == guest.value.id) return start(prepare)
        val g = store.find(id) ?: return
        if (g is GuestRecord.Local) {
            startLocal(prepare)
            return
        }
        val remote = g as GuestRecord.Remote
        val conn = connectionOf(id) ?: return
        if (conn.engine.state.value.up()) return
        val fresh = if (conn.record != remote) makeRemoteConnection(remote) else conn
        prepare(fresh.engine)
        fresh.engine.start(settings.of(remote)::vm, console)
        keepAlive()
        refreshUpGuests()
    }

    /** Stops guest [id] (gracefully for local, disconnect for remote), whether focused or not. */
    fun stop(id: String, ask: suspend (VmEngine) -> Boolean = { false }) {
        if (id == guest.value.id && !keepSessions) return stop()
        val g = store.find(id) ?: return
        if (g is GuestRecord.Local) {
            scope.launch { stopLocal { ask(local) } }
            return
        }
        val conn = remotes[id] ?: return
        if (id in stoppingIds.value) return
        stoppingIds.value += id
        if (id == guest.value.id) _stopping.value = true
        scope.launch {
            try {
                powerDown(conn.engine) { false }
            } finally {
                stoppingIds.value -= id
                if (id == guest.value.id) _stopping.value = false
                refreshUpGuests()
            }
        }
    }

    private fun boot(e: VmEngine) {
        if (e === local) {
            _localBoots.value++
            beforeLocalBoot(localSettings.memoryMb, e.memoryBesideRamMib)
            e.start(localSettings::vm, console)
        } else {
            e.start(settings::vm, console)
        }
        // After the engine claims Starting, so the service never starts into a Stopped state and quits.
        keepAlive()
    }

    /**
     * Starts the local VM and nothing else, whichever guest is active, [prepare] coming first; a stop of it in progress
     * finishes before that, as does [holdDisk], whose last start with a [prepare] is the one that counts.
     *
     * @return false when it's up already, or may not boot
     */
    fun startLocal(prepare: ((VmEngine) -> Unit)? = null): Boolean {
        if (_diskHeld.value) {
            afterHold = prepare ?: afterHold ?: {}
            return true
        }
        if (!local.capabilities.power) return false
        if (localGoingDown()) {
            scope.launch {
                localSettled()
                startLocal(prepare)
            }
            return true
        }
        return bootLocal(prepare ?: {})
    }

    private fun bootLocal(prepare: (VmEngine) -> Unit): Boolean {
        if (local.state.value.up() || !mayBoot()) return false
        // What runs it may be another since, and the app follows the engine it's connected to.
        followLocalEngine()
        prepare(local)
        boot(local)
        return true
    }

    /** Stops the local VM at once, as its agent may be what's broken, and boots it again after [prepare], whichever guest is active. */
    fun restartLocal(prepare: (VmEngine) -> Unit) {
        scope.launch {
            val e = local
            if (e.state.value.up()) {
                e.forceStop()
                e.state.first { !it.up() }
            }
            startLocal(prepare)
        }
    }

    /**
     * Stops the active guest and no other: gracefully where the app has power
     * over it, a hard stop following if it can't or doesn't in time; a remote
     * just disconnects, its machine and a local VM behind it staying up.
     * Under [holdDisk], which stops the VM itself, that one stays off after it.
     */
    fun stop() {
        if (_diskHeld.value && guest.value is GuestRecord.Local) {
            afterHold = null
            return
        }
        if (_stopping.value) return
        _stopping.value = true
        scope.launch { stopActive() }
    }

    /** The local VM is being stopped, so a start of it waits. */
    fun localGoingDown() = localStopping.value || (_stopping.value && guest.value is GuestRecord.Local)

    private suspend fun localSettled() = combine(localStopping, _stopping) { _, _ -> localGoingDown() }.first { !it }

    /**
     * Stops the local VM and nothing else, whichever guest is active: [ask] has its agent power it off, or says with false
     * that it can't, and what isn't down in time is stopped hard. Returns once the VM that was up is down, at once if none was.
     *
     * A start of it meanwhile boots it after that, and isn't undone by this. A stop of it already in progress is waited for
     * in place of [ask]. Under [holdDisk] the VM stays off after that, as with [stop].
     */
    suspend fun stopLocal(ask: suspend () -> Boolean) {
        if (_diskHeld.value) afterHold = null
        val e = local
        val boot = localBoots.value
        fun ended() = !e.state.value.up() || localBoots.value != boot
        fun othersStop() = _diskHeld.value || localGoingDown()
        // Again after each: a hold cut short leaves the VM up, and another stop may have begun by then.
        while (!ended() && othersStop()) {
            combine(e.state, localBoots, _diskHeld, _stopping, localStopping) { _, _, _, _, _ -> ended() || !othersStop() }.first { it }
        }
        if (!ended()) takeLocalDown(e, ask)
    }

    /** Ends the VM on [e], the local engine, by [ask] or hard, and returns once it's down. */
    private suspend fun takeLocalDown(e: VmEngine, ask: suspend () -> Boolean) {
        localStopping.value = true
        if (guest.value is GuestRecord.Local) _stopping.value = true
        try {
            powerDown(e, ask)
            e.state.first { !it.up() }
        } finally {
            localStopping.value = false
            // Behind a remote it's that one's. A switch here meanwhile made it this stop's.
            if (guest.value is GuestRecord.Local) _stopping.value = false
        }
    }

    /** [_stopping] is on, and goes off when the active guest is down, or told to be. */
    private suspend fun stopActive() {
        try {
            val e = engine.value
            powerDown(e) { askPoweroff(e, guest.value.id) }
        } finally {
            _stopping.value = false
        }
    }

    /**
     * Runs [work] on the local VM's disk with the VM down, whichever guest is active: it is stopped for that, and started
     * again after it if it was up, also when this fails. A start of it meanwhile waits for that too, and a stop leaves it
     * off. With [claim], [work] has the disk to itself ([DiskClaim]); without, a VM that was stopped hard may still be
     * ending, and writing.
     *
     * [work]'s false is a disk that mustn't boot: nothing starts then.
     *
     * @throws IllegalStateException when the disk is held already
     * @throws IOException when the disk isn't free in [diskFreeWaitMs], without [work] having run
     */
    suspend fun holdDisk(claim: Boolean, work: suspend () -> Boolean) {
        check(!_diskHeld.value) { "The VM's disk is busy. Try again when that's done." }
        _diskHeld.value = true
        afterHold = null
        var bootable = true
        try {
            // A VM found in another process only since the app connected is the one to stop, or the wait for its end is for ever.
            followLocalEngine()
            if (local.state.value.up() && !localGoingDown()) afterHold = {}
            // Nothing else keeps the process while the VM is off.
            keepAlive()
            localSettled()
            val e = local
            if (e.state.value.up()) takeLocalDown(e) { askPoweroff(e, GuestRecord.LOCAL_ID) }
            e.state.first { !it.up() }
            if (claim) claimDisk()
            bootable = work()
        } finally {
            try {
                // Before the start, which would find its disk taken.
                if (claim) withContext(NonCancellable + Dispatchers.IO) { disk.letGo() }
                val next = afterHold
                if (bootable && next != null) bootLocal(next)
            } finally {
                // After it, or the service would end between, and Android may refuse a new one from the background.
                _diskHeld.value = false
            }
        }
    }

    private suspend fun claimDisk() = withContext(Dispatchers.IO) {
        val giveUpAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(diskFreeWaitMs)
        while (true) {
            try {
                return@withContext disk.take()
            } catch (e: DiskBusy) {
                if (System.nanoTime() > giveUpAt) throw IOException("The VM hasn't confirmed it stopped, so its disk can't be copied. Try again shortly, or restart the app.", e)
            }
            delay(DISK_POLL_MS)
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

    /** [powerDown]'s ask of guest [id], which runs on [e]. */
    private suspend fun askPoweroff(e: VmEngine, id: String): Boolean {
        if (!e.capabilities.power) return false
        val ch = controlOf(id)
        if (e.ownProcess) {
            // Its VM may be one this process has only just found running, and its agent about to be reached.
            withTimeoutOrNull(REACH_MS) { combine(ch.link, e.state) { link, s -> link != ControlChannel.Link.Down || !s.up() }.first { it } }
        }
        return ch.link.value is ControlChannel.Link.Up && ch.request(Wire.TYPE_POWEROFF)
    }

    /** Stores an edit of [record], whose pin stays the store's; a connected remote takes it at its next start. */
    fun edit(record: GuestRecord) {
        if (record.id != guest.value.id) {
            store.edit(record)
            if (keepSessions && record is GuestRecord.Remote && remotes[record.id]?.engine?.state?.value?.up() != true) {
                makeRemoteConnection(record)
            }
            return
        }
        changeRecord {
            store.edit(record)
            true
        }
    }

    /** Whether remote [id] is watched while it has no session; false when it isn't one. */
    fun setWatch(id: String, on: Boolean): Boolean = if (id == guest.value.id) changeRecord { store.setWatch(id, on) } else store.setWatch(id, on)

    /**
     * The user confirmed [refusal]'s key: pins exactly that fingerprint, so a key
     * swapped again since is refused again, and connects if it's the active guest.
     *
     * @return false when the guest is gone, or its pin or address isn't what [refusal] was shown against
     */
    fun pinHostKey(refusal: HostKeyRefusal): Boolean {
        if (refusal.guest != guest.value.id) {
            if (!store.pinHostKey(refusal)) return false
            if (keepSessions) (store.find(refusal.guest) as? GuestRecord.Remote)?.let(::makeRemoteConnection)
            return true
        }
        if (!changeRecord { store.pinHostKey(refusal) }) return false
        start()
        return true
    }

    /** The ssh guest with [record]'s address, or null: [addMachine] adds none beside it. */
    fun knownMachine(record: GuestRecord.Remote): GuestRecord.Remote? = store.knownSsh(record)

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
        remoteWatchers.remove(id)?.cancel()
        remotes.remove(id)?.engine?.forceStop()
        remoteFlows.remove(id)
        refreshUpGuests()
        data.delete(g)
        if (!store.deleteFiles(id)) return false
        store.remove(id)
        settings.forget(g)
        if (keepSessions) onGuestRemoved(g) else features().guestRemoved(g)
        return true
    }

    private companion object {
        const val TAG = "ActiveGuest"
        const val GRACEFUL_STOP_MS = 30_000L

        /** How long a stop waits for the agent of a VM that was found running. */
        const val REACH_MS = 5_000L

        const val DISK_FREE_WAIT_MS = 10_000L
        const val DISK_POLL_MS = 100L

        // A first connection, with sshj's connect timeout to spare.
        const val TRUST_WAIT_MS = 60_000L
    }
}

/** [get] of this state, read through it: a change is there at once, where a collector's copy would come a moment late. */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
internal fun <T, R> StateFlow<T>.view(get: (T) -> R): StateFlow<R> {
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
