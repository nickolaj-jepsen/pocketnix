package dev.nickolaj.pocketnix.engine.avf

import dev.nickolaj.pocketnix.agent.AgentStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream

/**
 * All the engine asks of Android Virtualization Framework, in the app's own terms. One implementation reaches the hidden
 * API, [ReflectivePlatform], and is the only code that knows its names; a JVM test supplies another.
 */
internal interface AvfPlatform {
    /** What this phone's AVF declares. Touches no AVF code. */
    fun inspect(): AvfInspection

    /** The phone's VM manager, or null with none. */
    fun manager(): AvfManager?
}

internal interface AvfManager {
    /** `getCapabilities`' bits, or 0 when the call failed. */
    fun capabilities(): Int

    /** Whether AVF was built with networking: a guest asking for it otherwise gets no NIC. Null when it can't say. */
    fun networkBuiltIn(): Boolean?

    /**
     * The stored VM [spec.name][VmSpec.name], set up with [spec], or a new one. Its [AvfVm.got] says what the phone gave.
     *
     * @throws StoredVmUnusable when one stored from before can't take [spec]
     */
    fun open(spec: VmSpec): AvfVm

    /** Removes the stored VM. The disk isn't part of it. */
    fun delete(name: String)
}

internal interface AvfVm {
    /** What this phone made of the [VmSpec]. */
    val got: GotConfig

    fun setCallback(callback: AvfCallback)

    /** What the VM writes on its console. Reading needs no running VM. */
    fun consoleOutput(): ConsoleSource

    /** The VM's console input, or null where the phone has none. */
    fun consoleInput(): OutputStream?

    /**
     * Starts the VM. With [ram], virtmgr gets it as all of the VM's memory.
     *
     * @throws GuestRamNotCarried when [ram] couldn't go along, with no VM left by this call
     */
    fun run(ram: GuestRamBacking?)

    /** Asks the VM to end, which [AvfCallback.onStopped] tells of. */
    fun stop()

    /** Whether the VM runs. Conservatively true if it can't be asked. */
    fun isRunning(): Boolean

    /** A stream to a guest's vsock [port]. @throws IOException while nothing accepts there */
    fun connect(port: Long): AgentStream
}

internal interface AvfCallback {
    fun onError(code: Int, message: String?)

    fun onStopped(reason: Int)
}

/** The VM's output, in a way that a stop can end a read without closing what the platform owns. */
internal interface ConsoleSource : Closeable {
    /** Reads up to [buffer]'s size: the bytes read, 0 after [timeoutMs] with none, -1 at the end. */
    fun read(buffer: ByteArray, timeoutMs: Int): Int
}

/** What a launch asks of AVF. Pure data, which [planLaunch] decides. */
internal data class VmSpec(
    val name: String,
    val bootloader: String,
    val disk: String,
    val memoryMb: Int,
    /** One vCPU per host core, or else one. */
    val matchHostCpus: Boolean,
    val network: Boolean,
    val gpu: GpuChoice,
    val audio: Boolean,
    val balloon: Boolean
)

internal enum class GpuChoice(val launched: String) {
    GFXSTREAM("gfxstream"),
    TWO_D("2d"),
    NONE("none")
}

/** What a phone actually gave of a [VmSpec]. */
internal data class GotConfig(val gpu: GpuChoice, val audio: Boolean, val network: Boolean, val balloon: Boolean)

/** A descriptor to back all of a VM's RAM with. */
internal class GuestRamBacking(
    val descriptor: android.os.ParcelFileDescriptor,
    /** Guest-physical start. */
    val base: Long,
    val bytes: Long,
    /** The config this has to match, as only all of RAM works. */
    val memoryMb: Int,
    /** The config going to virtmgr carries it. */
    val carried: () -> Unit
)

/** A VM stored from an earlier launch can't take this launch's config; removing it is the cure. */
internal class StoredVmUnusable(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The guest RAM field couldn't reach virtmgr: no VM came of this attempt. */
internal class GuestRamNotCarried(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Android's VM service died under this launch, which restarting the app is the cure for. */
internal class VmServiceDied(cause: Throwable) : IOException("Android's VM service died. Restart the app to reach it again.", cause)

/** This phone's AVF lacks something a launch can't do without. The message says what, and what would have it. */
internal class AvfMissing(message: String, cause: Throwable? = null) : IOException(message, cause)
