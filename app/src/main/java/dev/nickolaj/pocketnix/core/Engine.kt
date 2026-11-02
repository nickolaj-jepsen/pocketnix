package dev.nickolaj.pocketnix.core

/**
 * What an engine can do for its guest. `VmEngine` exposes it as
 * `capabilities`, beside `id: String` and `requirements(context)`; code asks
 * these instead of testing for an engine type. `VmEngine.start` still sets
 * `Starting` before it returns, since `VmService` stops itself on an off phase.
 */
data class EngineCapabilities(
    /** The app can power the guest off and reboot it (else Stop only disconnects). */
    val power: Boolean,
    /** A systemd-boot menu can be reached on the console. */
    val bootMenu: Boolean,
    /** The guest's disk is a file in app storage (provision writes it, the balloon marks it). */
    val localDisk: Boolean,
    /** The guest's console reaches the app's console log. */
    val console: Boolean,
    /** Guest RAM the app maps, null when frames must cross as pixels. */
    val guestRam: GuestRamSpec?,
    /** The phone's GPU can back the guest's. */
    val gpu: Boolean,
    /** A virtio-snd speaker can back the guest's sound. */
    val sound: Boolean,
    /** The guest may return memory to the phone (balloon). */
    val reclaim: Boolean
) {
    companion object {
        /** An engine that boots nothing: a remote agent. */
        val REMOTE = EngineCapabilities(
            power = false,
            bootMenu = false,
            localDisk = false,
            console = false,
            guestRam = null,
            gpu = false,
            sound = false,
            reclaim = false
        )
    }
}

/**
 * Guest RAM's guest-physical start. The agent sends absolute page addresses;
 * only the app's native gather subtracts [base].
 */
data class GuestRamSpec(val base: Long)

/** Something the engine needs from the phone before it can start. */
data class Requirement(
    /** Stable, for tests and the control dump, e.g. `avf.feature`, `avf.grant.manage`. */
    val id: String,
    val satisfied: Boolean,
    /** How the user fixes it, shown when unsatisfied (an adb command, a setting). */
    val fix: String
)
