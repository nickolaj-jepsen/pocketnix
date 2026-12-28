package dev.nickolaj.pocketnix.engine.qemu

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.core.GuestRam
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** How a boot's processes ended. */
internal data class QemuExit(
    /** QMP's SHUTDOWN reason ([Qmp.shutdownReason]), null if QEMU went without one. */
    val shutdown: String?,
    /** What to tell the user if nobody asked for this. */
    val description: String
)

/** One boot's running processes, from QEMU's start until [QemuBooter.boot]'s `onExit`. */
internal interface QemuBoot {
    val dialer: AgentDialer

    /** The guest runs on RAM the app maps ([GuestRam.mapped]). */
    val guestRam: Boolean

    /** How many vCPUs it runs on, whatever [VmSettings.cpus] asked for. */
    val cpus: Int

    /** Asks QEMU to exit. */
    fun quit()

    /** Ends both children at once. */
    fun kill()

    /** Lets go of what the boot held, after its `onExit`. */
    fun release()
}

internal fun interface QemuBooter {
    /**
     * Starts the guest on [settings], with its console on [console]; `onExit`
     * comes once, on any thread, when both children have gone.
     *
     * @throws Exception when it can't, with nothing left running
     */
    fun boot(settings: VmSettings, console: ConsoleLog, onExit: (QemuExit) -> Unit): QemuBoot
}

/** Boots on the phone: the executables in nativeLibraryDir, as children of the app. */
internal class PhoneBooter(private val context: Context) : QemuBooter {
    override fun boot(settings: VmSettings, console: ConsoleLog, onExit: (QemuExit) -> Unit): QemuBoot = PhoneBoot(context, settings, console, onExit).also { it.start() }
}

private class PhoneBoot(
    private val context: Context,
    private val settings: VmSettings,
    private val console: ConsoleLog,
    private val onExit: (QemuExit) -> Unit
) : QemuBoot {
    private val dir = File(context.filesDir, DIR)
    private val started = System.currentTimeMillis()
    private val resolv = if (settings.network) ResolvConf(context, File(dir, RESOLV_CONF)) else null
    private val hadAnswer = AtomicBoolean(false)

    // What this boot holds, for release to close.
    private val held = mutableListOf<ParcelFileDescriptor>()

    @Volatile private var vsock: Child? = null

    @Volatile private var qemu: Child? = null

    @Volatile private var qmp: Qmp? = null

    @Volatile private var qmpReader: Thread? = null
    private val childrenLeft = AtomicInteger(2)
    private val firstExit = AtomicBoolean(false)

    @Volatile private var firstGone: String? = null

    override val dialer: AgentDialer = HybridVsockDialer(File(dir, VSOCK_SOCKET).path, Protocol.PORT.toInt()) {
        if (hadAnswer.compareAndSet(false, true)) Log.i(TAG, "the agent answered ${(System.currentTimeMillis() - started) / 1000} s after the launch")
    }

    override var guestRam = false
        private set

    override var cpus = 1
        private set

    fun start() {
        try {
            launch()
        } catch (e: Throwable) {
            kill()
            // A throw lets go of the disk, which QEMU may have open. No bound here: the lifecycle gives up on a launch that
            // stays, and keeps the disk for it.
            listOfNotNull(vsock, qemu).forEach { it.awaitGone() }
            release()
            throw e
        }
    }

    private fun launch() {
        dir.mkdirs()
        // Its sockets take any connection, so the directory is what keeps other apps out.
        Os.chmod(dir.path, OsConstants.S_IRWXU)
        for (name in listOf(VSOCK_SOCKET, VHOST_SOCKET)) File(dir, name).delete()
        val args = QemuArgs.load()
        val ram = GuestRam.create(QemuEngine.RAM, settings.memoryMb.toLong() shl 20, memfd = true)
        if (settings.guestRam) GuestRam.backsVm()
        guestRam = GuestRam.mapped
        cpus = if (settings.cpus == 1) 1 else args.smp
        resolv?.start()
        val lib = context.applicationInfo.nativeLibraryDir
        val env = System.getenv().map { (k, v) -> "$k=$v" } + "$SLIRP_RESOLV_CONF=${File(dir, RESOLV_CONF).path}"

        val v = Child("vhost-device-vsock", "$lib/$VSOCK_EXECUTABLE", args.vsock(mapOf("dir" to dir.path)), env, intArrayOf(), File(dir, "vsock.log"), ::childGone)
        vsock = v
        v.awaitStart()
        val socket = File(dir, VHOST_SOCKET)
        val socketBy = System.currentTimeMillis() + SOCKET_TIMEOUT_MS
        while (!socket.exists()) {
            if (System.currentTimeMillis() > socketBy || !v.alive) throw IOException("vhost-device-vsock made no socket: ${lastLine("vsock.log")}")
            Thread.sleep(SOCKET_POLL_MS)
        }

        val (con, conChild) = ParcelFileDescriptor.createSocketPair()
        val (mon, monChild) = ParcelFileDescriptor.createSocketPair()
        held += listOf(con, conChild, mon, monChild)
        val values = mapOf(
            "dir" to dir.path,
            "ramMib" to settings.memoryMb.toString(),
            "smp" to cpus.toString(),
            "ramFd" to ram.fd.toString(),
            "firmware" to "$lib/$QEMU_FIRMWARE",
            "disk" to DiskImage.file(context).path,
            "consoleFd" to conChild.fd.toString(),
            "qmpFd" to monChild.fd.toString(),
            "nic" to if (settings.network) "user,model=virtio-net-pci" else "none",
            "clockUsec" to TimeUnit.MILLISECONDS.toMicros(System.currentTimeMillis()).toString()
        )
        val q = Child("QEMU", "$lib/$QEMU_EXECUTABLE", args.qemu(values), env, intArrayOf(ram.fd, conChild.fd, monChild.fd), File(dir, "qemu.log"), ::childGone)
        qemu = q
        q.awaitStart()
        // Theirs now: QEMU's exit has to close these sockets for the readers to see it.
        conChild.close()
        monChild.close()
        held.remove(conChild)
        held.remove(monChild)

        val monitor = Qmp(FileInputStream(mon.fileDescriptor), FileOutputStream(mon.fileDescriptor))
        qmp = monitor
        val negotiated = CountDownLatch(1)
        var refused: Exception? = null
        qmpReader = Thread({
            try {
                monitor.negotiate()
                negotiated.countDown()
                monitor.follow()
            } catch (e: IOException) {
                refused = e
                negotiated.countDown()
            }
        }, "qemu-qmp").apply {
            isDaemon = true
            start()
        }
        if (!negotiated.await(QMP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) throw IOException("QEMU doesn't answer on QMP: ${lastLine("qemu.log")}")
        refused?.let { throw IOException("QEMU didn't start: ${lastLine("qemu.log").ifEmpty { it.message.orEmpty() }}") }

        console.input = FileOutputStream(con.fileDescriptor)
        Thread({ pump(FileInputStream(con.fileDescriptor)) }, "qemu-console").apply {
            isDaemon = true
            start()
        }
    }

    private fun pump(from: FileInputStream) {
        val buf = ByteArray(CONSOLE_BUFFER)
        try {
            while (true) {
                val n = from.read(buf)
                if (n < 0) break
                console.append(buf, 0, n)
            }
        } catch (_: IOException) {
            // The VM stopped and its console closed.
        }
    }

    private fun childGone(who: Child, status: String) {
        if (firstExit.compareAndSet(false, true)) firstGone = "${who.name} stopped: $status${lastLine(who.log.name).let { if (it.isEmpty()) "" else " ($it)" }}"
        // Neither is any use alone, and vhost-device-vsock doesn't exit with QEMU.
        vsock?.takeIf { it !== who }?.kill()
        qemu?.takeIf { it !== who }?.kill()
        if (childrenLeft.decrementAndGet() != 0) return
        // SHUTDOWN comes before QEMU's exit, but this thread may overtake its reader.
        qmpReader?.join(READER_JOIN_MS)
        onExit(QemuExit(qmp?.shutdownReason, firstGone.orEmpty()))
    }

    private fun lastLine(log: String): String = runCatching { File(dir, log).readLines().lastOrNull { it.isNotBlank() }.orEmpty().take(MAX_LOG_LINE) }.getOrDefault("")

    override fun quit() {
        try {
            qmp?.quit() ?: kill()
        } catch (e: IOException) {
            Log.w(TAG, "QMP quit: ${e.message}")
            kill()
        }
    }

    override fun kill() {
        vsock?.kill()
        qemu?.kill()
    }

    override fun release() {
        console.input = null
        resolv?.stop()
        held.forEach { runCatching { it.close() } }
        held.clear()
        GuestRam.release()
    }

    private companion object {
        const val TAG = "QemuEngine"
        const val DIR = "qemu"
        const val VSOCK_SOCKET = "vm.vsock"
        const val VHOST_SOCKET = "vhost.sock"
        const val RESOLV_CONF = "resolv.conf"

        // nix/qemu-android/slirp-resolv-conf.nix's.
        const val SLIRP_RESOLV_CONF = "SLIRP_RESOLV_CONF"
        const val SOCKET_TIMEOUT_MS = 10_000L
        const val SOCKET_POLL_MS = 20L
        const val QMP_TIMEOUT_MS = 30_000L
        const val READER_JOIN_MS = 2_000L
        const val CONSOLE_BUFFER = 16 * 1024
        const val MAX_LOG_LINE = 200
    }
}

/**
 * A child process and the thread that started it, which waits for it: the
 * child gets `PR_SET_PDEATHSIG` from that thread, so the thread lasts as long
 * as the child does. [onGone] comes on it, with how the child ended.
 */
private class Child(
    val name: String,
    path: String,
    args: List<String>,
    env: List<String>,
    keep: IntArray,
    val log: File,
    onGone: (Child, String) -> Unit
) {
    private val spawned = CountDownLatch(1)
    private val gone = CountDownLatch(1)

    @Volatile private var pid = 0

    @Volatile var alive = false
        private set

    init {
        Thread({
            // An uncaught exception here would take the app, and with it whatever else runs.
            try {
                pid = QemuNative.spawn(path, (listOf(path) + args).toTypedArray(), env.toTypedArray(), keep, log.path)
                alive = pid > 0
                spawned.countDown()
                if (pid > 0) {
                    Log.i(TAG, "$name is pid $pid")
                    val status = QemuNative.waitFor(pid)
                    synchronized(this) { alive = false }
                    gone.countDown()
                    onGone(this, describe(status))
                }
            } catch (e: Throwable) {
                Log.e(TAG, "$name's thread", e)
                if (pid == 0) pid = -OsConstants.ENOSYS
                spawned.countDown()
            }
            gone.countDown()
        }, "qemu-child-$name").apply {
            isDaemon = true
            start()
        }
    }

    /** @throws IOException when it couldn't start */
    fun awaitStart() {
        spawned.await()
        if (pid <= 0) throw IOException("$name didn't start: ${Os.strerror(-pid)}")
    }

    /** Returns once it has ended, at once if it never started. */
    fun awaitGone() = gone.await()

    // Under the lock, as a reaped pid may be another process's.
    @Synchronized
    fun kill() {
        if (alive) runCatching { Os.kill(pid, OsConstants.SIGKILL) }
    }

    private fun describe(status: Int): String = when {
        status < 0 -> Os.strerror(-status)
        status and SIGNAL_MASK != 0 -> "signal ${status and SIGNAL_MASK}"
        else -> "exit status ${status shr EXIT_SHIFT}"
    }

    private companion object {
        const val TAG = "QemuEngine"
        const val SIGNAL_MASK = 0x7f
        const val EXIT_SHIFT = 8
    }
}

/** spawn.c. Apart so that the JVM's tests of what's above load no library. */
internal object QemuNative {
    init {
        System.loadLibrary("pocketnix_qemu")
    }

    /** Starts [path]; see spawn.c. Returns the pid, or minus errno. */
    @JvmStatic external fun spawn(path: String, argv: Array<String>, envp: Array<String>, keep: IntArray, log: String): Int

    /** Waits for [pid]: its wait status, or minus errno. */
    @JvmStatic external fun waitFor(pid: Int): Int
}
