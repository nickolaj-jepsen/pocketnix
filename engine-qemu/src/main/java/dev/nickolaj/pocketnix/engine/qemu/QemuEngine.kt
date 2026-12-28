package dev.nickolaj.pocketnix.engine.qemu

import android.content.Context
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.GuestRamSpec
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.Launched
import dev.nickolaj.pocketnix.engine.MemoryLimit
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.engine.disk.BootOutcome
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.engine.disk.DiskLock
import dev.nickolaj.pocketnix.engine.disk.LaunchContext
import dev.nickolaj.pocketnix.engine.disk.LifecycleTimings
import dev.nickolaj.pocketnix.engine.disk.LocalBoot
import dev.nickolaj.pocketnix.engine.disk.LocalLauncher
import dev.nickolaj.pocketnix.engine.disk.LocalVmLifecycle
import dev.nickolaj.pocketnix.engine.disk.NO_DISK_MESSAGE
import java.io.IOException
import kotlinx.coroutines.flow.StateFlow

/**
 * The guest under QEMU's TCG, on the same disk image as AVF, for a phone without AVF or to compare with it.
 * Reachable with a [QemuBooter] of a test's, in place of [PhoneBooter].
 */
class QemuEngine internal constructor(private val context: Context, private val diskReserve: Long, booter: QemuBooter, timings: LifecycleTimings = TIMINGS) : VmEngine {
    constructor(context: Context, diskReserve: Long) : this(context, diskReserve, PhoneBooter(context))

    private val lifecycle = LocalVmLifecycle(TAG, Launcher(booter), timings, DiskLock.claim(context, ID))

    override val id = ID
    override val capabilities = CAPABILITIES
    override val agentLateMs = AGENT_LATE_MS

    // Its translation cache (`tbMib` in the argv file) fills within a boot; QEMU then holds about this much anonymous and file memory.
    override val memoryBesideRamMib = MemoryLimit.OVERHEAD_MIB + 350

    override fun requirements(context: Context): List<Requirement> = qemuRequirements(context)

    override val state: StateFlow<VmState> get() = lifecycle.state
    override val dialer: AgentDialer? get() = lifecycle.dialer
    override val launched: Launched? get() = lifecycle.launched
    override val guestReboots: Int get() = lifecycle.guestReboots

    override fun start(settings: () -> VmSettings, console: ConsoleLog) = lifecycle.start(settings, console)

    override fun forceStop() = lifecycle.forceStop()

    private inner class Launcher(private val booter: QemuBooter) : LocalLauncher {
        override fun launch(settings: VmSettings, console: ConsoleLog, context: LaunchContext): LocalBoot {
            val disk = DiskImage.file(this@QemuEngine.context)
            if (!disk.exists()) throw IOException(NO_DISK_MESSAGE)
            DiskImage.grow(this@QemuEngine.context, disk, DiskImage.hasBalloon(this@QemuEngine.context), diskReserve)
            val boot = OneBoot(settings, context)
            boot.running = booter.boot(settings, console, boot::onExit)
            return boot
        }
    }

    private class OneBoot(private val settings: VmSettings, private val context: LaunchContext) : LocalBoot {
        @Volatile lateinit var running: QemuBoot

        @Volatile private var exit: QemuExit? = null

        fun onExit(how: QemuExit) {
            exit = how
            context.exited()
        }

        override val dialer: AgentDialer get() = running.dialer

        override val launched: Launched
            get() = Launched(gpu = "none", gpuAsked = settings.gpu, gpuRefused = false, guestRam = running.guestRam, virtioSnd = false, memoryMb = settings.memoryMb, cpus = running.cpus)

        override fun stop() = running.quit()

        override fun kill() = running.kill()

        // Both children are reaped by then, and until then QEMU may write to the disk.
        override fun stillAlive(): Boolean = exit == null

        override fun outcome(stopRequested: Boolean): BootOutcome {
            val how = exit
            return when {
                stopRequested -> BootOutcome.Stopped
                how?.shutdown == GUEST_RESET -> BootOutcome.BootAgain("\r\n[The guest rebooted: booting it again.]\r\n", guestReboot = true)
                how?.shutdown == GUEST_SHUTDOWN -> BootOutcome.Stopped
                else -> BootOutcome.Failed(how?.description?.ifEmpty { null } ?: "QEMU stopped")
            }
        }

        override fun release() = running.release()
    }

    companion object {
        const val ID = "qemu"

        /** The virt board's: where its RAM starts, which `QemuBoot` reads too. */
        val RAM = GuestRamSpec(0x4000_0000L)

        val CAPABILITIES = EngineCapabilities(
            power = true,
            bootMenu = true,
            localDisk = true,
            console = true,
            guestRam = RAM,
            gpu = false,
            sound = false,
            reclaim = true,
            // More vCPUs are slower here, see engine-qemu/AGENTS.md.
            allCores = false
        )

        // QMP's SHUTDOWN reasons (`-action reboot=shutdown` makes a guest's reboot an exit).
        private const val GUEST_RESET = "guest-reset"
        private const val GUEST_SHUTDOWN = "guest-shutdown"

        private const val TAG = "QemuEngine"

        /** TCG is slow, and a boot takes minutes (`engine-qemu/AGENTS.md`). */
        private const val AGENT_LATE_MS = 10 * 60_000L

        /** How long a quit has to flush the disk before QEMU is killed. */
        private const val QUIT_GRACE_MS = 5_000L

        private val TIMINGS = LifecycleTimings(killAfterMs = QUIT_GRACE_MS, silentBootMs = AGENT_LATE_MS)
    }
}
