package dev.nickolaj.pocketnix.engine.avf

import android.os.ParcelFileDescriptor
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.core.GuestRamSpec
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue

/** A phone with everything, unless a test says otherwise. */
internal val FULL_PHONE = AvfInspection(
    manager = true,
    framework = true,
    membersVisible = true,
    customImage = true,
    gpuFlagTypes = List(5) { Boolean::class.javaObjectType },
    gpuBackendSetter = true,
    audio = true,
    autoMemoryBalloon = true,
    network = NetworkApi.CUSTOM_BUILDER,
    rawConfigBinder = true
)

/** AVF as a test tells it to be. What a VM did is its [FakeVm]'s to say. */
internal class FakePlatform(var phone: AvfInspection = FULL_PHONE) : AvfPlatform {
    val vms = CopyOnWriteArrayList<FakeVm>()
    var hasManager = true
    var capabilities = 3
    var networkBuiltIn: Boolean? = true
    val deletes = CopyOnWriteArrayList<String>()

    /** A throw for this many of the next opens, then none. */
    var openFailures = 0
    var deleteFailure: Exception? = null

    /** Called in each [AvfVm.run], with its VM, before it returns: a throw is the run's. */
    var onRun: (FakeVm, GuestRamBacking?) -> Unit = { _, _ -> }

    /** Called in each open, before the VM is made. */
    var onOpen: (VmSpec) -> Unit = {}

    // The platform keeps one object per name: one callback slot, one status, whichever open a caller came through.
    @Volatile var slot: AvfCallback? = null

    @Volatile var running = false

    override fun inspect() = phone

    override fun manager(): AvfManager? = if (hasManager) Manager() else null

    private inner class Manager : AvfManager {
        override fun capabilities() = this@FakePlatform.capabilities

        override fun networkBuiltIn() = this@FakePlatform.networkBuiltIn

        override fun open(spec: VmSpec): AvfVm {
            onOpen(spec)
            if (openFailures > 0) {
                openFailures--
                throw StoredVmUnusable("it can't take this config")
            }
            return FakeVm(spec, this@FakePlatform).also { vms += it }
        }

        override fun delete(name: String) {
            deleteFailure?.let { throw it }
            deletes += name
        }
    }
}

internal class FakeVm(val spec: VmSpec, private val platform: FakePlatform) : AvfVm {
    override val got = GotConfig(spec.gpu, spec.audio, spec.network, spec.balloon)

    /** What this VM says of itself, through the platform's one slot: its end sets the status only if it's the latest. */
    val callbacks = object : AvfCallback {
        override fun onError(code: Int, message: String?) {
            platform.slot?.onError(code, message)
        }

        override fun onStopped(reason: Int) {
            if (platform.vms.lastOrNull() === this@FakeVm) platform.running = false
            platform.slot?.onStopped(reason)
        }
    }
    var ran = false
    var ramOnRun: GuestRamBacking? = null
    val stops = CountDownLatch(1)
    var stopCalls = 0

    /** What a stop does: the platform answering, by default. */
    var onStop: () -> Unit = { callbacks.onStopped(1) }

    /** The platform's one status, as this VM's only caller sees it. */
    var running: Boolean
        get() = platform.running
        set(value) {
            platform.running = value
        }
    val consoleOut = FakeConsole()
    val consoleIn = ByteArrayOutputStream()
    var dial: () -> AgentStream = { throw IOException("nothing accepts") }

    override fun setCallback(callback: AvfCallback) {
        platform.slot = callback
    }

    override fun consoleOutput() = consoleOut

    override fun consoleInput(): OutputStream = consoleIn

    override fun run(ram: GuestRamBacking?) {
        // Running from the moment the platform has it, as an end during `run` has to be able to say otherwise.
        running = true
        try {
            platform.onRun(this, ram)
        } catch (e: Exception) {
            running = false
            throw e
        }
        ramOnRun = ram
        ram?.carried?.invoke()
        ran = true
    }

    override fun stop() {
        stopCalls++
        stops.countDown()
        running = false
        onStop()
    }

    override fun status() = if (running) VmStatus.RUNNING else VmStatus.STOPPED

    override fun connect(port: Long): AgentStream = dial()
}

internal class FakeConsole : ConsoleSource {
    val lines = LinkedBlockingQueue<ByteArray>()

    @Volatile var closed = false

    override fun read(buffer: ByteArray, block: Boolean): Int {
        val next = (if (block) lines.take() else lines.poll()) ?: return 0
        System.arraycopy(next, 0, buffer, 0, next.size)
        return next.size
    }

    override fun wake() {
        lines.add(ByteArray(0))
    }

    override fun close() {
        closed = true
    }
}

internal class FakeRam : GuestRamSource {
    var failCreate = false
    var created = 0
    var released = 0

    @Volatile var backing = false
    var lastBytes = 0L

    override fun create(spec: GuestRamSpec, bytes: Long): ParcelFileDescriptor {
        if (failCreate) throw IllegalStateException("no shared memory")
        created++
        lastBytes = bytes
        return ParcelFileDescriptor(null as ParcelFileDescriptor?)
    }

    override fun backsVm() {
        backing = true
    }

    override fun mapped() = backing

    override fun release() {
        released++
        backing = false
    }
}
