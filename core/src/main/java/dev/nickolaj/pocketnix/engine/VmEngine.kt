package dev.nickolaj.pocketnix.engine

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.EngineInfo
import dev.nickolaj.pocketnix.core.VmState
import kotlinx.coroutines.flow.StateFlow

/** The settings' name for [VmSettings.cpus], for an engine that sends someone there. */
const val ALL_CORES_SETTING = "Use all of the phone's cores"

/** The set-once hardware the app UI owns (docs/configuration.md), but for [gpu] and [gui], the guest's last config's. */
data class VmSettings(
    val memoryMb: Int,
    /** 1, or 0 for one vCPU per host core. */
    val cpus: Int,
    val network: Boolean,
    /** The phone's GPU through gfxstream, where AVF offers it: what the guest's last config asked for. */
    val gpu: Boolean = false,
    /** A virtio-snd speaker (no microphone), played through AAudio. */
    val audio: Boolean = false,
    /**
     * Guest RAM in the app's memory ([dev.nickolaj.pocketnix.core.GuestRam]), where the engine has it.
     * AVF's sound device can't run on it, so [audio] wins.
     */
    val guestRam: Boolean = true,
    /** The guest's last config had a GUI, which is what [guestRam] is for; true before the first config. */
    val gui: Boolean = true
)

/** What a launch gave the VM, which may be less than its [VmSettings] asked for. */
data class Launched(
    /** The VM's GPU: `gfxstream`, `2d` or `none`. */
    val gpu: String,
    /** [VmSettings.gpu]. */
    val gpuAsked: Boolean,
    /** A GPU launch failed or ended before its agent answered, so this process's later launches go without. */
    val gpuRefused: Boolean,
    /** The VM runs on guest RAM the app maps ([VmSettings.guestRam]). */
    val guestRam: Boolean,
    /** [VmSettings.audio]'s virtio-snd. */
    val virtioSnd: Boolean,
    val memoryMb: Int,
    /** How many vCPUs, or 0 for one per host core. */
    val cpus: Int
)

/** The debug dump's line for [launched], null before a launch or for an engine that boots nothing. */
fun engineLine(launched: Launched?): String = launched?.run {
    "engine gpu=$gpu gpuAsked=$gpuAsked gpuRefused=$gpuRefused guestRam=$guestRam virtioSnd=$virtioSnd"
} ?: "engine launched=none"

/** What runs the guest: a VM on the phone, or what reaches an agent on another machine. */
interface VmEngine : EngineInfo {
    val state: StateFlow<VmState>

    /** Dials the guest agent; non-null while [state] is Running. */
    val dialer: AgentDialer?

    /**
     * Boots the guest with [settings], read at every launch (a reboot's too);
     * the hvc0 console goes to [console]. [state] leaves Stopped before this
     * returns.
     */
    fun start(settings: () -> VmSettings, console: ConsoleLog)

    /** The last start's, null until that has launched. */
    val launched: Launched? get() = null

    /** The VM runs in a process of its own, which keeps itself alive and outlives this one. */
    val ownProcess: Boolean get() = false

    /** How many guest reboots this engine booted again, in this process; a stop and a later start count none. */
    val guestReboots: Int get() = 0

    /** Stops the VM at once, without asking the guest. */
    fun forceStop()

    /** How long a running guest's agent may stay silent before that looks like a generation that won't boot. */
    val agentLateMs: Long get() = AGENT_LATE_MS

    /** What the app and this engine hold beside guest RAM, which Android's memory limit ([MemoryLimit]) counts too. */
    val memoryBesideRamMib: Int get() = MemoryLimit.OVERHEAD_MIB

    companion object {
        /** [agentLateMs] for a guest with hardware virtualisation, whose agent answers in seconds. */
        const val AGENT_LATE_MS = 120_000L
    }
}
