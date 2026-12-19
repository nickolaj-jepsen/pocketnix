package dev.nickolaj.pocketnix.vmproc

import android.os.IBinder
import android.os.ParcelFileDescriptor
import dev.nickolaj.pocketnix.FakeLocalEngine
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.agent.SocketStream
import dev.nickolaj.pocketnix.core.GuestRamSpec
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.Launched
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.VmSettings
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Waits until [condition] holds; throws naming [what] after a while. */
internal fun await(what: String, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 10_000
    while (!condition()) {
        check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
        Thread.sleep(5)
    }
}

/** Time that passes when told to. */
internal class FakeLater : Later {
    private class Waiting(val delay: Long, val due: Long, val action: () -> Unit)

    private val waiting = ArrayList<Waiting>()
    private var now = 0L

    override fun after(ms: Long, action: () -> Unit) {
        synchronized(waiting) { waiting += Waiting(ms, now + ms, action) }
    }

    fun pass(ms: Long) {
        val due = synchronized(waiting) {
            now += ms
            waiting.filter { it.due <= now }.also { waiting.removeAll(it) }
        }
        due.forEach { it.action() }
    }

    /** Waits until something is to happen after [ms], and lets that long pass. */
    fun elapse(ms: Long) {
        await("a wait of $ms ms") { synchronized(waiting) { waiting.any { it.delay == ms } } }
        pass(ms)
    }
}

/** Descriptors that stand for TCP streams, as android.jar's hold nothing. */
internal class JvmCrossing : Crossing {
    private val streams = Collections.synchronizedMap(IdentityHashMap<ParcelFileDescriptor, AgentStream>())

    /** Reads begun on any stream. */
    val reads = AtomicInteger()

    /** The streams handed out, in order. */
    val opened = CopyOnWriteArrayList<AgentStream>()

    /** The host's guest RAM, null for none to share. */
    @Volatile var shared: ParcelFileDescriptor? = null

    class Mapped(val memory: ParcelFileDescriptor, val base: Long, val bytes: Long)

    /** The guest RAM mapped here. */
    @Volatile var mapped: Mapped? = null

    @Volatile var onAdopt: () -> Unit = {}

    fun descriptor(of: AgentStream): ParcelFileDescriptor = ParcelFileDescriptor(null as ParcelFileDescriptor?).also { streams[it] = of }

    override fun socketPair(): Pair<ParcelFileDescriptor, ParcelFileDescriptor> = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
        val one = Socket(server.inetAddress, server.localPort)
        descriptor(SocketStream(one)) to descriptor(SocketStream(server.accept()))
    }

    override fun stream(socket: ParcelFileDescriptor): AgentStream {
        val real = streams.remove(socket) ?: throw IOException("no such descriptor")
        val counted = object : InputStream() {
            override fun read(): Int = real.input.read()

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads.incrementAndGet()
                return real.input.read(b, off, len)
            }
        }
        return object : AgentStream by real {
            override val input = counted
        }.also { opened += it }
    }

    /** [dialer], whose streams another process can have. */
    fun handingOver(dialer: AgentDialer) = AgentDialer {
        val ours = dialer.dial()
        object : AgentStream by ours {
            override fun handOver(): ParcelFileDescriptor = descriptor(ours)

            // Given away: what's the new owner's stays open.
            override fun close() = Unit
        }
    }

    override fun shareRam(): ParcelFileDescriptor? = shared

    override fun adoptRam(memory: ParcelFileDescriptor, spec: GuestRamSpec, bytes: Long) {
        onAdopt()
        mapped = Mapped(memory, spec.base, bytes)
    }

    override fun releaseRam() {
        mapped = null
    }
}

/** The host's engine: [FakeLocalEngine] with a console, a launch's result and a stop that may go unanswered. */
internal class HostEngine(dialer: AgentDialer, private val fake: FakeLocalEngine = FakeLocalEngine(dialer)) : VmEngine by fake {
    override val state get() = fake.state
    lateinit var console: ConsoleLog

    @Volatile override var launched: Launched? = null

    @Volatile override var guestReboots = 0

    @Volatile var hung = false

    @Volatile var startFails: Throwable? = null

    @Volatile var starts = 0

    /** The state a start leaves, for the test to take from there. */
    @Volatile var startsAs: VmState = VmState.Running

    private lateinit var settings: () -> VmSettings

    /** What each launch was given. */
    val given = CopyOnWriteArrayList<VmSettings>()

    override fun start(settings: () -> VmSettings, console: ConsoleLog) {
        startFails?.let { throw it }
        starts++
        this.console = console
        this.settings = settings
        state.value = startsAs
        given += settings()
    }

    /** The guest boots again, with nobody looking in between. */
    fun reboot() {
        guestReboots++
        state.value = VmState.Starting
        given += settings()
        state.value = VmState.Running
    }

    override fun forceStop() {
        if (!hung) fake.forceStop()
    }
}

/** A binding to [host]. */
internal class FakePort(private val host: () -> IVmHost) : HostPort {
    /** Whether a binding brings a connection, or waits for [connect]. */
    @Volatile var connects = true

    @Volatile var events: HostPort.Events? = null
    val binds = AtomicInteger()
    val unbinds = AtomicInteger()

    override fun bind(events: HostPort.Events) {
        this.events = events
        binds.incrementAndGet()
        if (connects) connect()
    }

    fun connect() = events!!.onUp(host())

    override fun unbind() {
        unbinds.incrementAndGet()
    }
}

private val nobody = AgentDialer { throw IOException("no agent") }

/** One engine [id] whose VM has a process of its own, with both ends of that and nothing in between; [agent]'s is its guest. */
internal class HostedVm(id: String, agent: AgentDialer = nobody) {
    private val crossing = JvmCrossing()

    /** The engine in the VM's process. */
    val engine = crossing.handingOver(agent).let { HostEngine(it, FakeLocalEngine(it, id)) }
    val host = VmHost(listOf(engine), crossing, FakeLater(), pid = 4242)
    val port = FakePort { host }

    /** The time of [hosted]. */
    val later = FakeLater()

    /** The engine in the app's. */
    val hosted = HostedEngine(FakeLocalEngine(nobody, id), port, crossing, later) {}
}

/** The app's main process, as a [VmHost] sees it. */
internal class FakeClient(@Volatile var settings: VmSettings = VmSettings(memoryMb = 1024, cpus = 1, network = true)) : IVmClient.Stub() {
    val states = CopyOnWriteArrayList<VmStatusParcel>()
    private val recipients = CopyOnWriteArrayList<IBinder.DeathRecipient>()

    @Volatile private var dead = false

    override fun onState(status: VmStatusParcel) {
        states += status
    }

    override fun settings(): VmSettingsParcel {
        check(!dead) { "dead" }
        return settings.parcel()
    }

    override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
        recipients += recipient
    }

    fun die() {
        dead = true
        recipients.forEach { it.binderDied() }
    }
}
