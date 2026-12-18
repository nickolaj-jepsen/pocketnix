package dev.nickolaj.pocketnix.engine.avf

import dev.nickolaj.pocketnix.engine.VmSettings
import java.util.concurrent.atomic.AtomicBoolean

/** What this process has seen a phone refuse. Each can only happen once, so fallbacks can't go on forever. */
internal class Refusals {
    private val gpu = AtomicBoolean(false)
    private val guestRam = AtomicBoolean(false)

    val gpuRefused: Boolean get() = gpu.get()
    val guestRamRefused: Boolean get() = guestRam.get()

    /** Whether this was news. */
    fun refuseGpu(): Boolean = gpu.compareAndSet(false, true)

    /** Whether this was news. */
    fun refuseGuestRam(): Boolean = guestRam.compareAndSet(false, true)
}

/** A launch's decisions. All of the exclusions between what [VmSettings] asks are here. */
internal data class LaunchPlan(val spec: VmSpec, val guestRam: Boolean, val why: List<String>)

/**
 * What to ask AVF for: [settings] less what this process has seen refused and what this phone doesn't have.
 * A guest's sound device can't run on app-made RAM (`engine-avf/AGENTS.md`), so audio wins; nor can the balloon's
 * free-page reporting, so the balloon follows the RAM: a guest without a GUI, which has no frames to carry, is better off with the balloon.
 */
internal fun planLaunch(settings: VmSettings, refusals: Refusals, phone: AvfInspection, disk: String): LaunchPlan {
    val why = ArrayList<String>()
    val guestRam = when {
        !settings.guestRam -> false

        !settings.gui -> {
            why += "guest RAM off: the guest has no GUI, so its free memory can go back"
            false
        }

        settings.audio -> {
            why += "guest RAM off: the sound device can't run on it"
            false
        }

        refusals.guestRamRefused -> {
            why += "guest RAM off: this process saw it refused"
            false
        }

        !phone.rawConfigBinder -> {
            why += "guest RAM off: this phone's AVF has no way to carry it"
            false
        }

        else -> true
    }
    val gpu = when {
        !phone.gpuSupported -> {
            // Such a revision doesn't use the minimal binary, by what's seen of them, so no `2d` is needed either.
            why += "no GPU config: this phone's AVF has none"
            GpuChoice.NONE
        }

        settings.gpu && !refusals.gpuRefused -> GpuChoice.GFXSTREAM

        settings.network -> GpuChoice.TWO_D

        else -> GpuChoice.NONE
    }
    val spec = VmSpec(
        name = AvfEngine.VM_NAME,
        bootloader = AvfEngine.UBOOT,
        disk = disk,
        memoryMb = settings.memoryMb,
        matchHostCpus = settings.cpus != 1,
        network = settings.network,
        gpu = gpu,
        audio = settings.audio,
        balloon = !guestRam
    )
    return LaunchPlan(spec, guestRam, why)
}

/** A phone that isn't known to lack GpuConfig: on a JVM or a fake, or one that has it. */
private val AvfInspection.gpuSupported: Boolean get() = gpuFlagTypes != null
