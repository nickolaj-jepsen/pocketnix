package dev.nickolaj.pocketnix.engine.qemu

import android.content.Context
import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.GuestRamSpec
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.Launched
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Boots the app's disk image, the same one AVF boots, under QEMU's TCG as a
 * child process: for phones without AVF, and A/B tests on phones with it. A
 * child's crash takes the guest, not the app. [diskReserve]: [DiskImage.grow]'s
 * reserve.
 */
class QemuEngine internal constructor(
    private val context: Context,
    private val diskReserve: Long,
    private val booter: QemuBooter
) : VmEngine {
    constructor(context: Context, diskReserve: Long) : this(context, diskReserve, PhoneBooter(context))

    private val _state = MutableStateFlow<VmState>(VmState.Stopped)
    override val state: StateFlow<VmState> = _state.asStateFlow()
    override val id = ID
    override val capabilities = CAPABILITIES

    // Under TCG the agent answers minutes after the launch: about 2 with the app in front, 5 behind it, on a fast phone.
    override val agentLateMs = 600_000L

    override fun requirements(context: Context): List<Requirement> = qemuRequirements(context)

    // Lifecycle work runs here, one at a time.
    private val lifecycle = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "qemu-lifecycle") }

    @Volatile private var boot: QemuBoot? = null

    // Bumped per launch so a previous boot's late exit can't touch the current one.
    private var generation = 0L

    @Volatile private var stopRequested = false

    @Volatile override var launched: Launched? = null
        private set

    // Written on the lifecycle thread only.
    @Volatile override var guestReboots = 0
        private set

    override val dialer: AgentDialer? get() = boot?.dialer

    override fun start(settings: () -> VmSettings, console: ConsoleLog) {
        // Claimed here, not on the lifecycle thread: the foreground service
        // starting alongside stops itself if it still sees Stopped.
        synchronized(this) {
            if (_state.value == VmState.Starting || _state.value == VmState.Running) return
            stopRequested = false
            _state.value = VmState.Starting
        }
        lifecycle.execute { launch(settings, console) }
    }

    private fun launch(settingsOf: () -> VmSettings, console: ConsoleLog) {
        if (stopRequested) {
            _state.value = VmState.Stopped
            return
        }
        val gen = ++generation
        try {
            // Read per launch: a guest reboot picks up what changed in Settings since.
            val settings = settingsOf()
            val disk = DiskImage.file(context)
            check(disk.exists()) { "No disk image yet: set it up in the app, or run `pocketnix provision --image …`" }
            DiskImage.grow(context, disk, DiskImage.hasBalloon(context), diskReserve)
            val b = booter.boot(settings, console) { exit -> lifecycle.execute { exited(gen, exit, settingsOf, console) } }
            boot = b
            launched = Launched(gpu = "none", gpuAsked = settings.gpu, gpuRefused = false, guestRam = b.guestRam, virtioSnd = false)
            // A stop that came meanwhile is queued behind this, and takes it from here.
            if (!stopRequested) _state.value = VmState.Running
            Log.i(TAG, "VM running (${settings.memoryMb} MB, cpus=${settings.cpus}, network=${settings.network}, guestRam=${b.guestRam})")
        } catch (e: Throwable) {
            Log.e(TAG, "VM start failed", e)
            _state.value = VmState.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun exited(gen: Long, exit: QemuExit, settings: () -> VmSettings, console: ConsoleLog) {
        val b = boot
        if (gen != generation || b == null) return
        Log.i(TAG, "VM stopped: ${exit.shutdown ?: exit.description}")
        boot = null
        b.release()
        when {
            stopRequested || exit.shutdown == SHUTDOWN_POWEROFF -> _state.value = VmState.Stopped

            exit.shutdown == SHUTDOWN_REBOOT -> {
                guestReboots++
                console.append("\r\n[pocketnix: the guest rebooted; starting it again]\r\n")
                _state.value = VmState.Starting
                launch(settings, console)
            }

            else -> _state.value = VmState.Failed(exit.description)
        }
    }

    override fun forceStop() {
        stopRequested = true
        lifecycle.execute {
            val b = boot
            if (b == null) {
                if (_state.value != VmState.Starting) _state.value = VmState.Stopped
                return@execute
            }
            b.quit()
            // QEMU flushes its disk first, if it can.
            lifecycle.schedule({ if (boot === b) b.kill() }, QUIT_MS, TimeUnit.MILLISECONDS)
        }
    }

    companion object {
        const val ID = "qemu"

        // The virt board's RAM starts here.
        internal val RAM = GuestRamSpec(base = 0x4000_0000L)

        val CAPABILITIES = EngineCapabilities(
            power = true,
            bootMenu = true,
            localDisk = true,
            console = true,
            guestRam = RAM,
            gpu = false,
            sound = false,
            reclaim = true
        )

        private const val TAG = "QemuEngine"

        // `-action reboot=shutdown` has QEMU exit on a guest reboot too, so the engine boots it again.
        private const val SHUTDOWN_REBOOT = "guest-reset"
        private const val SHUTDOWN_POWEROFF = "guest-shutdown"
        private const val QUIT_MS = 3_000L
    }
}
