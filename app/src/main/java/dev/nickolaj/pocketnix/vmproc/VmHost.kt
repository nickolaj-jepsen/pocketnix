package dev.nickolaj.pocketnix.vmproc

import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.VmSettings
import java.io.IOException
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The local VM, in the process that holds it: the app's main process calls this through [HostedEngine], and this process's
 * service shows [notice] and holds the phone awake for [wake]. One per process, whose VM needs no client: it outlives each.
 */
internal class VmHost(
    /** The engines that boot the guest on this phone, all of them down. */
    private val engines: List<VmEngine>,
    private val crossing: Crossing = AppCrossing,
    private val later: Later = later("vm-host-later"),
    private val pid: Int = Process.myPid()
) : IVmHost.Stub() {
    private val console = ConsoleLog()

    /** Held for a start and for [retire], so that only one of them has its way. */
    private val starting = Any()
    private var retired = false

    /** The one that runs the guest, or did last. */
    @Volatile private var engine = engines.first()

    /** What the last launch was given. */
    @Volatile private var lastSettings: VmSettings? = null

    /** Held while a state is read and told, so that the last one told is the last one there was; and for the client's fields. */
    private val telling = Any()
    private var client: IVmClient? = null
    private var death: IBinder.DeathRecipient? = null
    private var told: VmStatusParcel? = null

    /** What a lost client's wake lock is kept for, until it runs out or a client has a reason of its own. */
    private var grace: Any? = null

    private val _state = MutableStateFlow<VmState>(VmState.Stopped)

    /** The VM's, as the client is told it. */
    val state: StateFlow<VmState> = _state.asStateFlow()

    private val _notice = MutableStateFlow<HostNoticeParcel?>(null)

    /** The client's last, null without a client that has said. */
    val notice: StateFlow<HostNoticeParcel?> = _notice.asStateFlow()

    private val _wake = MutableStateFlow<String?>(null)

    /** Why the phone is kept awake, null when it needn't be. A lost client's reason stays for [CLIENT_GRACE_MS]. */
    val wake: StateFlow<String?> = _wake.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Executors.newSingleThreadExecutor { Thread(it, "vm-host").apply { isDaemon = true } }.asCoroutineDispatcher())

    init {
        for (e in engines) scope.launch { e.state.collect { if (e === engine) guard("telling a state") { publish() } } }
    }

    override fun start(engineId: String, settings: VmSettingsParcel): Boolean = answering {
        synchronized(starting) {
            if (retired) return@answering false
            val e = engines.firstOrNull { it.id == engineId } ?: error("This app has no engine $engineId.")
            if (engine.state.value.up()) {
                check(e === engine) { "The VM already runs on ${engine.id}." }
                return@answering true
            }
            lastSettings = settings.settings()
            engine = e
            e.start(::settingsForLaunch, console)
        }
        // Before the caller attaches, which must not be told of the Stopped before this.
        tellLaunch()
        true
    }

    /**
     * Tells of a launch's Starting and of what comes after it, which following the state can miss: one that ends where the
     * last did, before anyone looks, is no change. The client's guest RAM would be the last boot's.
     */
    private fun tellLaunch() {
        val e = engine
        publish()
        scope.launch {
            e.state.first { it != VmState.Starting }
            guard("telling a launch's end") { publish() }
        }
    }

    private fun settingsForLaunch(): VmSettings {
        tellLaunch()
        val asked = synchronized(telling) { client }
        if (asked != null) {
            try {
                lastSettings = asked.settings().settings()
            } catch (e: Exception) {
                Log.w(TAG, "the app didn't say its settings, booting with the last: $e")
            }
        }
        return checkNotNull(lastSettings)
    }

    /**
     * Refuses every start from here on, which the process's service asks for before it ends the process: a start that crossed
     * the end then knows to wait for the next process.
     *
     * @return false, and nothing refused, while a VM is up
     */
    fun retire(): Boolean = synchronized(starting) {
        retired = retired || !engine.state.value.up()
        retired
    }

    override fun attach(client: IVmClient) = answering {
        synchronized(telling) {
            this.client?.let { old -> death?.let { runCatching { old.asBinder().unlinkToDeath(it, 0) } } }
            this.client = client
            told = null
            val recipient = IBinder.DeathRecipient { lost(client) }
            death = recipient
            try {
                client.asBinder().linkToDeath(recipient, 0)
            } catch (e: RemoteException) {
                Log.w(TAG, "the app went as it attached: $e")
                lost(client)
            }
            publish()
        }
    }

    private fun lost(gone: IVmClient) {
        synchronized(telling) {
            if (client !== gone) return
            Log.i(TAG, "the app's process is gone; the VM is ${_state.value}")
            client = null
            death = null
            _notice.value = null
            if (_wake.value == null) return
            val mine = Any()
            grace = mine
            later.after(CLIENT_GRACE_MS) { graceOver(mine) }
        }
    }

    private fun graceOver(which: Any) {
        synchronized(telling) {
            if (grace !== which) return
            grace = null
            _wake.value = _notice.value?.wake
        }
    }

    private fun publish() {
        synchronized(telling) { tell() }
    }

    // Under [telling].
    private fun tell() {
        val e = engine
        val now = e.state.value
        client?.let { tell(it, e, now) }
        // Last, as whoever sees the VM's end here may end the process, which the client must have heard before that.
        _state.value = now
    }

    // Under [telling].
    private fun tell(to: IVmClient, e: VmEngine, now: VmState) {
        val status = VmStatusParcel().also {
            it.state = when (now) {
                VmState.Stopped -> VmStatusParcel.STOPPED
                VmState.Starting -> VmStatusParcel.STARTING
                VmState.Running -> VmStatusParcel.RUNNING
                is VmState.Failed -> VmStatusParcel.FAILED
            }
            it.failure = (now as? VmState.Failed)?.message
            it.launched = e.launched?.parcel()
            it.guestReboots = e.guestReboots
            it.pid = pid
        }
        if (status == told) return
        told = status
        try {
            to.onState(status)
        } catch (e: RemoteException) {
            Log.w(TAG, "telling the app: $e")
        }
    }

    override fun forceStop() = answering { engine.forceStop() }

    override fun dial(): ParcelFileDescriptor = answering {
        val stream = (engine.dialer ?: throw IOException("The VM isn't running.")).dial()
        // Closed already if it was given; else nobody has it.
        stream.use { it.handOver() } ?: throw IOException("The agent's connection can't leave this process.")
    }

    override fun guestRam(): GuestRamParcel? = answering {
        val spec = engine.capabilities.guestRam ?: return@answering null
        val settings = lastSettings ?: return@answering null
        val shared = crossing.shareRam() ?: return@answering null
        GuestRamParcel().also {
            it.memory = shared
            it.base = spec.base
            it.bytes = settings.memoryMb.toLong() shl 20
        }
    }

    override fun console(replay: Boolean): ParcelFileDescriptor = answering {
        val (ours, theirs) = crossing.socketPair()
        try {
            serveConsole(crossing.stream(ours), replay)
        } catch (e: Throwable) {
            theirs.close()
            throw e
        }
        theirs
    }

    private fun serveConsole(stream: AgentStream, replay: Boolean) {
        val sink = ConsoleLog.Sink { data, offset, count ->
            try {
                stream.output.write(data, offset, count)
                true
            } catch (e: IOException) {
                // Behind for too long, or gone. Closed, so that a reader who's only behind can tell that it missed some.
                Log.w(TAG, "a console's reader is lost: $e")
                stream.close()
                false
            }
        }
        if (!replay) console.listen(sink)
        try {
            Thread({
                guard("a console") {
                    stream.use {
                        // Here, as the recorded output can be more than a socket holds and its reader has yet to get it.
                        if (replay) console.attach(sink)
                        passInput(it)
                    }
                }
                console.detach(sink)
            }, "vm-host-console").apply { isDaemon = true }.start()
        } catch (e: Throwable) {
            console.detach(sink)
            stream.close()
            throw e
        }
    }

    private fun passInput(from: AgentStream) {
        val buffer = ByteArray(INPUT_BYTES)
        while (true) {
            val n = from.input.read(buffer)
            if (n < 0) return
            val to = console.input ?: continue
            try {
                to.write(buffer, 0, n)
                to.flush()
            } catch (e: IOException) {
                Log.w(TAG, "console input: $e")
            }
        }
    }

    override fun setNotice(notice: HostNoticeParcel) {
        synchronized(telling) {
            _notice.value = notice
            // A client that has just come back doesn't know yet what the guest's agent asks for.
            if (notice.wake == null && grace != null) return
            grace = null
            _wake.value = notice.wake
        }
    }

    companion object {
        private const val TAG = "VmHost"
        private const val INPUT_BYTES = 4096

        /** How long a lost client's wake lock stays: a guest's inhibitor outlives a restart of the app. */
        const val CLIENT_GRACE_MS = 120_000L

        /** How long a process whose VM may still write to the disk is kept once the VM is reported down. */
        const val CLAIM_GRACE_MS = 60_000L

        /** How long a process waits for a start. */
        const val NO_START_MS = 30_000L

        /** How long a client has to unbind once its VM is down, which says that it has heard. */
        const val TELL_MS = 2_000L

        /**
         * Whether the process is done, as its service asks of itself. Ending it lets go of the disk and ends whatever it still has running.
         *
         * @param up the VM is up, or on its way
         * @param diskHeld the disk is still claimed, for a VM that isn't known to have ended
         * @param hadVm a VM has run since the service was last started
         * @param abandoned the last client unbound
         * @param downMs since the last VM was up, or since the service was last started
         */
        fun done(up: Boolean, diskHeld: Boolean, hadVm: Boolean, abandoned: Boolean, downMs: Long): Boolean = when {
            up -> false
            diskHeld -> downMs >= CLAIM_GRACE_MS
            else -> abandoned || downMs >= if (hadVm) TELL_MS else NO_START_MS
        }
    }
}
