package dev.nickolaj.pocketnix.vmproc

import android.os.Process
import android.os.RemoteException
import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.core.GuestRamSpec
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.Launched
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.VmSettings
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * An engine whose VM runs in a process of its own ([VmHost]), as the app's main process has it. What it can do and needs is
 * [local]'s word, which is never started here.
 *
 * Every call to the other process is made on one worker thread, in order, but for a dial, which the dialer's caller waits
 * for. The state is the other process's word too; what can't be known is never Stopped.
 */
internal class HostedEngine(
    private val local: VmEngine,
    private val port: HostPort,
    private val crossing: Crossing = AppCrossing,
    private val later: Later = later("hosted-vm-later"),
    private val kill: (pid: Int) -> Unit = Process::killProcess
) : VmEngine by local {
    private val lock = Any()

    /** A VM's time here, from a start or an [adopt] until its end is published. Set under [lock]. */
    @Volatile private var session: Session? = null

    /** The last session ended without a word on its VM, which may run on. Under [lock]. */
    private var lostTouch = false

    /** A VM was started or adopted here: this process knows of it, whatever became of it. */
    @Volatile var used = false
        private set

    private val _state = MutableStateFlow<VmState>(VmState.Stopped)
    override val state: StateFlow<VmState> = _state.asStateFlow()

    @Volatile override var dialer: AgentDialer? = null
        private set

    @Volatile override var launched: Launched? = null
        private set

    /** Counted by the process that holds the VM, so from none for each. */
    @Volatile override var guestReboots = 0
        private set

    override val ownProcess get() = true

    private val _deaths = MutableStateFlow(0)

    /** How many times the VM's process ended under a VM that nobody stopped. */
    val deaths: StateFlow<Int> = _deaths.asStateFlow()

    private val worker = ThreadPoolExecutor(1, 1, IDLE_S, TimeUnit.SECONDS, LinkedBlockingQueue()) { Thread(it, "hosted-vm").apply { isDaemon = true } }.apply { allowCoreThreadTimeOut(true) }

    // The worker's alone.
    private var notice: HostNoticeParcel? = null
    private var reading: AgentStream? = null

    private inner class Session(val ask: () -> VmSettings, val console: ConsoleLog, val adopting: Boolean) {
        /** The binding whose events count. */
        @Volatile var events: HostPort.Events? = null

        /** The process, once it has taken the start or been attached to: its end is the VM's from then on. */
        @Volatile var host: IVmHost? = null

        /** [host]'s, 0 until it has told a state. */
        @Volatile var pid = 0

        /** Its VM may be up already, so that only the process can say it's not. */
        @Volatile var mayBeUp = adopting

        // Under [lock].
        var stopRequested = false
        var killPlanned = false

        // The worker's alone.
        var stopAsked = false
        var ramMapped = false

        val client = object : IVmClient.Stub() {
            override fun onState(status: VmStatusParcel) = work(this@Session, "a state") { told(this@Session, status) }

            override fun settings(): VmSettingsParcel = answering { ask().parcel() }
        }
    }

    override fun start(settings: () -> VmSettings, console: ConsoleLog) = begin(Session(settings, console, adopting = false))

    /**
     * Takes up the VM that another process of the app's runs already, as the disk's lock says one does, with what [start]
     * would be given. [state] is Starting until that process has said; Stopped if its VM has ended meanwhile.
     */
    fun adopt(settings: () -> VmSettings, console: ConsoleLog) = begin(Session(settings, console, adopting = true))

    private fun begin(s: Session) {
        synchronized(lock) {
            if (session != null) return
            session = s
            used = true
            s.mayBeUp = s.mayBeUp || lostTouch
            lostTouch = false
            dialer = null
            launched = null
            _state.value = VmState.Starting
        }
        try {
            later.after(CONNECT_MS) {
                work(s, "the connection's deadline") {
                    if (s.host == null) end(s, VmState.Failed(if (s.mayBeUp) "The VM's process didn't answer." else "The VM's process didn't start."), mayRunOn = s.mayBeUp)
                }
            }
            work(s, "binding") { bind(s) }
        } catch (e: Throwable) {
            // No thread to be had. This may be the main thread, where a throw ends the process.
            Log.e(TAG, "no thread for a start", e)
            publishEnd(s, VmState.Failed("The phone couldn't start a thread: ${e.message ?: e}"), mayRunOn = s.mayBeUp)
        }
    }

    /** Runs [task] on the worker if [s] is still what's going on by then. */
    private fun work(s: Session, what: String, task: () -> Unit) = worker.execute { if (session === s) guard(what, task) }

    private fun bind(s: Session) {
        val events = object : HostPort.Events {
            override fun onUp(host: IVmHost) = work(s, "a connection") { if (s.events === this) up(s, host) }

            override fun onDown() = work(s, "a lost connection") { if (s.events === this) down(s) }
        }
        s.events = events
        port.bind(events)
    }

    /** For a process that ended, or is about to, with no VM of this session's on it: the next one takes the start, if it comes in time. */
    private fun bindAgain(s: Session) {
        s.events = null
        closeConsole()
        later.after(AGAIN_MS) { work(s, "binding again") { bind(s) } }
        port.unbind()
    }

    private fun up(s: Session, host: IVmHost) {
        if (s.host != null) return
        try {
            // First, so that no output is missed; and attached last, as the state is this start's only once it's taken.
            readConsole(s, host, replay = s.mayBeUp)
            if (!s.adopting) {
                val stop = stopRequested(s)
                // [forceStop]'s own turn ends it.
                if (stop && !s.mayBeUp) return
                if (!stop && !host.start(id, s.ask().parcel())) return bindAgain(s)
            }
            s.host = host
            host.attach(s.client)
            notice?.let { host.setNotice(it) }
        } catch (e: RemoteException) {
            Log.w(TAG, "the VM's process went as it was asked: $e")
            // With a start taken, its end is what the binding tells.
            if (s.host == null) bindAgain(s)
            return
        } catch (e: Exception) {
            // One that ran before this is no less the user's for that.
            if (!s.mayBeUp) s.host?.let { runCatching { it.forceStop() } }
            return end(s, VmState.Failed(e.message ?: e.toString()), mayRunOn = s.mayBeUp || s.host != null)
        }
        if (stopRequested(s)) askToStop(s, host)
    }

    private fun down(s: Session) {
        if (s.host == null) return bindAgain(s)
        val asked = stopRequested(s)
        end(s, if (asked) VmState.Stopped else VmState.Failed(DIED))
        if (!asked) _deaths.value++
    }

    private fun told(s: Session, status: VmStatusParcel) {
        val host = s.host ?: return
        s.pid = status.pid
        launched = status.launched?.launched()
        guestReboots = status.guestReboots
        when (status.state) {
            VmStatusParcel.STARTING -> {
                releaseRam(s)
                synchronized(lock) {
                    dialer = null
                    _state.value = VmState.Starting
                }
            }

            VmStatusParcel.RUNNING -> {
                // Before anyone sees Running, as the GUI asks for it when the agent's link comes up.
                adoptRam(s, host)
                synchronized(lock) {
                    dialer = AgentDialer { dial(host) }
                    _state.value = VmState.Running
                }
            }

            VmStatusParcel.FAILED -> end(s, VmState.Failed(status.failure.orEmpty()))

            else -> end(s, VmState.Stopped)
        }
    }

    private fun adoptRam(s: Session, host: IVmHost) {
        releaseRam(s)
        try {
            val ram = host.guestRam() ?: return
            crossing.adoptRam(ram.memory, GuestRamSpec(ram.base), ram.bytes)
            s.ramMapped = true
        } catch (e: Throwable) {
            Log.w(TAG, "no guest RAM here, so frames cross as pixels", e)
        }
    }

    private fun releaseRam(s: Session) {
        if (!s.ramMapped) return
        s.ramMapped = false
        crossing.releaseRam()
    }

    private fun dial(host: IVmHost): AgentStream {
        val socket = try {
            host.dial()
        } catch (e: Exception) {
            throw IOException(e.message ?: e.toString(), e)
        }
        return crossing.stream(socket ?: throw IOException("The VM's process gave no connection."))
    }

    /** The end of [s], as far as this process goes: the last things the console said may still come, and its VM [mayRunOn]. */
    private fun end(s: Session, state: VmState, mayRunOn: Boolean = false) {
        s.console.input = null
        s.events = null
        if (s.host == null) closeConsole()
        guard("guest RAM") { releaseRam(s) }
        guard("unbinding") { port.unbind() }
        publishEnd(s, state, mayRunOn)
    }

    private fun publishEnd(s: Session, state: VmState, mayRunOn: Boolean = false) {
        synchronized(lock) {
            if (session !== s) return
            session = null
            lostTouch = mayRunOn
            dialer = null
            _state.value = state
        }
    }

    /** Stops the VM, its whole process too if it doesn't answer. A new one whose start no process has taken yet never runs. */
    override fun forceStop() {
        val s = synchronized(lock) {
            val s = session
            if (s == null) {
                if (_state.value != VmState.Stopped && !lostTouch) _state.value = VmState.Stopped
                return
            }
            if (s.stopRequested) return
            s.stopRequested = true
            s
        }
        // Not the worker's, which may be what waits for an answer.
        if (s.host != null) killLater(s)
        work(s, "a stop") {
            val host = s.host
            if (host != null) {
                askToStop(s, host)
            } else if (!s.mayBeUp) {
                end(s, VmState.Stopped)
            }
        }
    }

    private fun stopRequested(s: Session) = synchronized(lock) { s.stopRequested }

    private fun askToStop(s: Session, host: IVmHost) {
        if (s.stopAsked) return
        s.stopAsked = true
        killLater(s)
        host.forceStop()
    }

    private fun killLater(s: Session) {
        synchronized(lock) {
            if (s.killPlanned) return
            s.killPlanned = true
        }
        later.after(STOP_WAIT_MS) {
            if (session !== s) return@after
            val pid = s.pid
            Log.w(TAG, "a stop had no answer in time; ending the VM's process ($pid)")
            if (pid != 0) {
                // The binding tells of its end.
                kill(pid)
            } else {
                work(s, "a stop's deadline") { end(s, VmState.Failed("The VM's process doesn't answer. Restart the app to reach it again."), mayRunOn = true) }
            }
        }
    }

    /** What the VM's process says on its notification from now on, and whether it keeps the phone awake: for this VM and any later one. */
    fun setNotice(to: HostNoticeParcel) = worker.execute {
        if (notice != to) {
            notice = to
            guard("a notice") { session?.host?.setNotice(to) }
        }
    }

    /** Puts the VM's console through to [s]'s, with [note] before it. Without one the VM runs all the same. */
    private fun readConsole(s: Session, host: IVmHost, replay: Boolean, note: String? = null) {
        closeConsole()
        val stream = try {
            crossing.stream(host.console(replay))
        } catch (e: RemoteException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "no console", e)
            return
        }
        reading = stream
        s.console.input = stream.output
        Thread({
            guard("a console") {
                note?.let(s.console::append)
                stream.use { copy(it, s.console) }
            }
            later.after(AGAIN_MS) { work(s, "a lost console") { if (reading === stream) consoleLost(s) } }
        }, "hosted-vm-console").apply { isDaemon = true }.start()
    }

    private fun copy(from: AgentStream, to: ConsoleLog) {
        val buffer = ByteArray(CONSOLE_BYTES)
        while (true) {
            val n = from.input.read(buffer)
            if (n < 0) return
            to.append(buffer, 0, n)
        }
    }

    // The VM is up, so this process was too far behind: the VM's doesn't wait for it.
    private fun consoleLost(s: Session) {
        s.host?.let { readConsole(s, it, replay = false, note = "\r\n[pocketnix: some of the console's output was skipped here.]\r\n") }
    }

    private fun closeConsole() {
        reading?.close()
        reading = null
    }

    companion object {
        private const val TAG = "HostedEngine"
        private const val CONSOLE_BYTES = 16 * 1024

        /** How long the VM's process has to come up and take a start. */
        const val CONNECT_MS = 20_000L

        /** How long a stop waits before it ends the VM's process: longer than an engine takes to give up on its own. */
        const val STOP_WAIT_MS = 15_000L

        /** How long before another try at what was just lost. */
        const val AGAIN_MS = 250L

        const val DIED = "The VM's process ended, which powered off the VM."
    }
}
