package dev.nickolaj.pocketnix

import android.content.Context
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.Frames
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.Features
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.engine.avf.AvfEngine
import dev.nickolaj.pocketnix.engine.disk.DiskClaim
import dev.nickolaj.pocketnix.engine.remote.SshIdentity
import dev.nickolaj.pocketnix.engine.remote.SshKeys
import dev.nickolaj.pocketnix.engine.remote.remoteEngine
import dev.nickolaj.pocketnix.hostfs.SharedFolders
import dev.nickolaj.pocketnix.hostfs.UriGrants
import dev.nickolaj.pocketnix.terminal.FontCache
import dev.nickolaj.pocketnix.terminal.Tab
import dev.nickolaj.pocketnix.terminal.Tabs
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.terminal.backend
import java.io.Closeable
import java.io.File
import java.security.KeyPairGenerator
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A guest's agent: counts its tab streams and records what the control stream asks. */
class RigAgent(
    features: Map<String, Int>? = Protocol.FEATURES,
    /** What its config says; null for one that sends none. */
    config: JSONObject? = null
) : Closeable {
    val tabsOpened = AtomicInteger()
    val tabsEnded = AtomicInteger()
    val controlOpened = AtomicInteger()

    /** The control requests, by type. */
    val asked = CopyOnWriteArrayList<String>()

    private val agent = FakeAgent(
        features = features,
        answer = { hello -> if (hello.optString("stream") == Wire.STREAM_PTY) mapOf("tab" to "agent-tab") else emptyMap() }
    ) { c ->
        when (c.hello.optString("stream")) {
            Wire.STREAM_CONTROL -> {
                controlOpened.incrementAndGet()
                config?.let { c.send(JSONObject(it.toString()).put("type", Wire.TYPE_CONFIG)) }
                while (true) {
                    val req = c.readJson() ?: break
                    val type = req.optString("type")
                    asked += type
                    c.send(JSONObject().put("type", type).put("id", req.optInt("id")))
                }
            }

            Wire.STREAM_PTY -> if (c.hello.has("tab")) {
                // A closed tab whose stream was lost reattaches its session only to end it: no tab of its own.
                while (true) if ((Frames.read(c.input) ?: break).type == Frames.CLOSE) break
            } else {
                tabsOpened.incrementAndGet()
                try {
                    while (Frames.read(c.input) != null) {
                        // A session lasts until its stream ends.
                    }
                } finally {
                    tabsEnded.incrementAndGet()
                }
            }
        }
    }

    val dialer: AgentDialer get() = agent.dialer
    val port: Int get() = agent.port

    override fun close() = agent.close()
}

/** The phone's own VM, without a VM: [dialer]'s agent is its guest while it runs. */
class FakeLocalEngine(private val agentDialer: AgentDialer, override val id: String = AvfEngine.ID, override val agentLateMs: Long = VmEngine.AGENT_LATE_MS) : VmEngine {
    override val state = MutableStateFlow<VmState>(VmState.Stopped)
    override val capabilities = AvfEngine.CAPABILITIES
    override val dialer: AgentDialer? get() = agentDialer.takeIf { state.value == VmState.Running }

    /** What the phone still lacks, by [Requirement.id]. */
    var unmet: List<String> = emptyList()
    var forceStops = 0

    /** A hard stop takes its time, as one does in a process of its own: [state] is then the test's to end. */
    var slowToStop = false

    /** Called as a start begins. */
    var onStart: () -> Unit = {}

    @Volatile override var ownProcess = false

    @Volatile override var guestReboots = 0

    /** Reads the settings a launch would, as a guest's reboot does. */
    lateinit var lastSettings: () -> VmSettings

    /** The thread of each reading of [requirements]. */
    val askedOn = CopyOnWriteArrayList<Thread>()

    override fun requirements(context: Context): List<Requirement> {
        askedOn += Thread.currentThread()
        return unmet.map { Requirement(it, false, "fix $it") }
    }

    override fun start(settings: () -> VmSettings, console: ConsoleLog) {
        lastSettings = settings
        onStart()
        state.value = VmState.Running
    }

    override fun forceStop() {
        forceStops++
        if (!slowToStop) state.value = VmState.Stopped
    }
}

/** Records the persisted permissions released. */
class RecordedGrants : UriGrants {
    val released = CopyOnWriteArrayList<String>()

    override fun readOnly(uri: String) = false

    override fun release(uri: String) {
        released += uri
    }
}

/** Counts attaches, and what guest each saw. */
class AttachLog : Feature {
    override val id = "attach-log"
    val attachedTo = CopyOnWriteArrayList<String>()
    val detaches = CopyOnWriteArrayList<Boolean>()

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        attachedTo += host.guest.value.id
    }

    override fun detach(closeWindows: Boolean) {
        detaches += closeWindows
    }
}

/**
 * The app's guests over [filesDir], with a real store, settings, control link,
 * feature host and terminal, and [localDialer]'s agent as the local VM's guest;
 * everything runs on a thread of its own, the main thread's stand-in.
 */
class GuestRig(
    val filesDir: File,
    localDialer: AgentDialer,
    debug: Boolean = true,
    blocker: () -> String? = { null },
    disk: DiskClaim = DiskClaim.None,
    mayBoot: () -> Boolean = { true },
    seed: () -> GuestStore.Seed = { GuestStore.Seed() },
    sshKeys: SshKeys = SshKeys { SshIdentity(KeyPairGenerator.getInstance("Ed25519").generateKeyPair(), "test") }
) : Closeable {
    private val thread = Executors.newSingleThreadExecutor()
    private val dispatcher = thread.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val context = FakeContext(filesDir)
    val store = GuestStore(filesDir, AvfEngine.ID, seed)
    val settings = Settings(
        { name -> SharedKnobPrefs(context.getSharedPreferences(name, Context.MODE_PRIVATE)) },
        { store.active.value },
        KnobInputs(AppInfo("1.0", debug), emptySet())
    )
    val local = FakeLocalEngine(localDialer)
    val control = ControlChannel(io, "test")
    val grants = RecordedGrants()
    val folders = SharedFolders(context, { store.active.value }, { store.guests.value }, grants)
    var keptAlive = 0
    val active: ActiveGuest
    val attaches = AttachLog()
    val terminal = TerminalFeature(
        Tabs(android.content.ContextWrapper(null), ConsoleLog().backend(), "test"),
        FontCache(File(filesDir, "fonts-cache"), "test"),
        control,
        { active.engine.value.dialer },
        "test",
        { settings.terminalColors },
        { settings.terminalColors = it }
    )
    val host: Features

    init {
        lateinit var features: Features
        active = runBlocking(dispatcher) {
            ActiveGuest(
                store,
                { local },
                { remoteEngine(it, debug, sshKeys) },
                settings,
                ConsoleLog(),
                control,
                scope,
                debug,
                { features },
                AndroidGuestData(context, folders),
                { keptAlive++ },
                blocker,
                disk = disk,
                diskFreeWaitMs = DISK_WAIT_MS,
                mayBoot = mayBoot
            ).also { a ->
                features = Features(
                    scope,
                    listOf(attaches, terminal),
                    control,
                    { a.engine.value.dialer },
                    a.state.map { it == VmState.Running }.stateIn(scope, SharingStarted.Eagerly, a.state.value == VmState.Running),
                    a.capabilities,
                    a.guest,
                    AppInfo("1.0", debug),
                    settings,
                    MutableStateFlow(false)
                )
            }
        }
        host = features
    }

    /** Starts [block] on the rig's thread. */
    fun launch(block: suspend () -> Unit) {
        scope.launch { block() }
    }

    /** Runs [block] on the rig's thread. */
    fun <T> onHost(block: suspend () -> T): T = runBlocking { withContext(dispatcher) { block() } }

    /** Waits until [condition] holds on the rig's thread; throws naming [what] after a while. */
    fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (!onHost { condition() }) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(POLL_MS)
        }
    }

    /** The terminal tabs now. */
    fun ptyTabs(): List<Tab> = terminal.tabs.all().filter { it.kind is Tab.Kind.Pty }

    override fun close() {
        control.stop()
        scope.cancel()
        io.cancel()
        thread.shutdownNow()
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L

        /** Long enough for a claim that's refused a few times, as short as it is for one that always is. */
        const val DISK_WAIT_MS = 500L
        const val POLL_MS = 10L
    }
}
