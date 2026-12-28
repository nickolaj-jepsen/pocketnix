package dev.nickolaj.pocketnix.vmproc

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructTimeval
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.core.GuestRam
import dev.nickolaj.pocketnix.core.GuestRamSpec
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.engine.Launched
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.engine.avf.descriptorStream
import java.io.IOException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** What both processes do with descriptors and memory. A JVM test has its own, as only a phone has either. */
internal interface Crossing {
    /** Two ends of a stream socket, whose writes fail rather than wait long for the other end. */
    fun socketPair(): Pair<ParcelFileDescriptor, ParcelFileDescriptor>

    /**
     * The stream over [socket], which it takes over.
     *
     * @throws IOException with [socket] closed
     */
    fun stream(socket: ParcelFileDescriptor): AgentStream

    /** [GuestRam.share]. */
    fun shareRam(): ParcelFileDescriptor?

    /** [GuestRam.adopt]. */
    fun adoptRam(memory: ParcelFileDescriptor, spec: GuestRamSpec, bytes: Long)

    /** [GuestRam.release]. */
    fun releaseRam()
}

internal object AppCrossing : Crossing {
    /** How long a console's writer waits for a reader that has stalled, with the socket's buffer full. */
    private const val STALL_MS = 5_000L

    override fun socketPair(): Pair<ParcelFileDescriptor, ParcelFileDescriptor> {
        val ends = ParcelFileDescriptor.createSocketPair()
        try {
            for (end in ends) Os.setsockoptTimeval(end.fileDescriptor, OsConstants.SOL_SOCKET, OsConstants.SO_SNDTIMEO, StructTimeval.fromMillis(STALL_MS))
        } catch (e: ErrnoException) {
            for (end in ends) runCatching { end.close() }
            throw IOException("a socket's timeout: ${e.message}", e)
        }
        return ends[0] to ends[1]
    }

    override fun stream(socket: ParcelFileDescriptor): AgentStream = descriptorStream(socket)

    override fun shareRam(): ParcelFileDescriptor? = GuestRam.share()

    override fun adoptRam(memory: ParcelFileDescriptor, spec: GuestRamSpec, bytes: Long) = GuestRam.adopt(memory, spec, bytes)

    override fun releaseRam() = GuestRam.release()
}

/** Runs an action once, after a while, on a thread that the action mustn't hold up. */
internal fun interface Later {
    fun after(ms: Long, action: () -> Unit)
}

/** A [Later] on a thread named [name], which is there only while something waits. */
internal fun later(name: String): Later {
    val timer = ScheduledThreadPoolExecutor(1) { Thread(it, name).apply { isDaemon = true } }
    timer.setKeepAliveTime(IDLE_S, TimeUnit.SECONDS)
    timer.allowCoreThreadTimeOut(true)
    return Later { ms, action -> timer.schedule({ guard(name, action) }, ms, TimeUnit.MILLISECONDS) }
}

/** How long a thread with nothing to do stays. */
internal const val IDLE_S = 10L

/** Answers a call from the other process with [block]'s result, or its error's message in the one type of exception both ends use. */
internal inline fun <T> answering(block: () -> T): T = try {
    block()
} catch (e: Throwable) {
    // Binder carries only a few types, and an Error would end the process.
    throw IllegalStateException(e.message ?: e.toString(), e)
}

internal fun VmSettings.parcel() = VmSettingsParcel().also {
    it.memoryMb = memoryMb
    it.cpus = cpus
    it.network = network
    it.gpu = gpu
    it.audio = audio
    it.guestRam = guestRam
    it.gui = gui
}

internal fun VmSettingsParcel.settings() = VmSettings(memoryMb = memoryMb, cpus = cpus, network = network, gpu = gpu, audio = audio, guestRam = guestRam, gui = gui)

internal fun Launched.parcel() = LaunchedParcel().also {
    it.gpu = gpu
    it.gpuAsked = gpuAsked
    it.gpuRefused = gpuRefused
    it.guestRam = guestRam
    it.virtioSnd = virtioSnd
    it.memoryMb = memoryMb
    it.cpus = cpus
}

internal fun LaunchedParcel.launched() = Launched(gpu = gpu, gpuAsked = gpuAsked, gpuRefused = gpuRefused, guestRam = guestRam, virtioSnd = virtioSnd, memoryMb = memoryMb, cpus = cpus)
