package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.disk.DiskFs
import dev.nickolaj.pocketnix.engine.remote.SshKeys
import dev.nickolaj.pocketnix.service.VmService
import dev.nickolaj.pocketnix.vmproc.HostedEngine
import java.io.Closeable
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** The app's real [Vm], features and all, with [localDialer]'s agent as the local VM's guest. */
internal class VmRig(
    files: File,
    localDialer: AgentDialer,
    engines: Set<String> = setOf("avf"),
    localLateMs: Long = VmEngine.AGENT_LATE_MS,
    otherLateMs: Long = VmEngine.AGENT_LATE_MS,
    /** The app's coroutines start at once, as on Main.immediate, also while its parts are made; else each waits its turn. */
    immediate: Boolean = false,
    sshKeys: SshKeys = SshKeys { error("this rig has no SSH key") },
    /** The local engines with a process of their own, which the app's own knob chooses. */
    hosted: List<HostedEngine> = emptyList(),
    diskHeldElsewhere: () -> String? = { null },
    diskFs: DiskFs = NioDiskFs(),
    val jobs: FakeJobPhone = FakeJobPhone(),
    watchRestMs: Long = 20,
    /** Called before the app starts. */
    prepare: (FakeContext) -> Unit = {}
) : Closeable {
    /** [local] and the phone's other local engine, whichever the local record names. */
    val other = FakeLocalEngine(localDialer, "qemu", otherLateMs)

    private val thread = Executors.newSingleThreadExecutor()
    private val posted = thread.asCoroutineDispatcher()
    private val main = if (immediate) Immediate(posted, thread.submit<Thread> { Thread.currentThread() }.get()) else posted
    val local = FakeLocalEngine(localDialer, agentLateMs = localLateMs)
    val context = FakeContext(files).also(prepare)

    /** The foreground services asked for, in order. */
    val keepers = CopyOnWriteArrayList<Class<*>>()

    /** The ones Android refuses. */
    val refused = CopyOnWriteArraySet<Class<*>>()

    /** The app's service says it runs once it's started. */
    @Volatile var serviceAnswers = true
    private lateinit var made: Vm
    val vm = runBlocking(main) {
        Vm(context, main, posted, AppEngines(listOf(local, other), engines, debug = true, hosted, vmProcessKnob(context, debug = true), diskHeldElsewhere, sshKeys), diskFs, {
            check(it !in refused) { "not from the background" }
            keepers += it
            if (it == VmService::class.java) thread.execute { if (serviceAnswers) made.serviceStarted() }
        }, watchRestMs) { jobs.world }.also { made = it }
    }

    fun <T> onMain(block: suspend () -> T): T = runBlocking { withContext(main) { block() } }

    /** Waits until [condition] holds on the main thread's stand-in; throws naming [what] after a while. */
    fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (!onMain { condition() }) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(POLL_MS)
        }
    }

    /** Boots the active local guest and waits for its agent. */
    fun boot() {
        onMain { vm.start() }
        awaitUp()
    }

    fun awaitUp() = await("the link") { vm.control.link.value is ControlChannel.Link.Up }

    fun awaitDown() = await("the link's end") { vm.control.link.value !is ControlChannel.Link.Up }

    override fun close() {
        vm.close()
        thread.shutdownNow()
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val POLL_MS = 10L
    }
}

/** To [posted], whose thread is [own], what Main.immediate is to Main. */
private class Immediate(private val posted: CoroutineDispatcher, private val own: Thread) : CoroutineDispatcher() {
    override fun isDispatchNeeded(context: CoroutineContext): Boolean = Thread.currentThread() !== own

    override fun dispatch(context: CoroutineContext, block: Runnable) = posted.dispatch(context, block)
}
