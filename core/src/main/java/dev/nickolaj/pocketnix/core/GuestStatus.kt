package dev.nickolaj.pocketnix.core

/**
 * The active guest as every status surface tells it: its [phase], and whether this phone [boots] it or only connects to
 * it, which decides the words. A surface with room for more, or a tap to offer, says its own for those phases.
 */
data class GuestStatus(val phase: VmPhase, val boots: Boolean) {
    /** A few words, for a line with other things on it. */
    val short: String
        get() = when (phase) {
            VmPhase.Stopped -> "Stopped"
            is VmPhase.Failed -> "Failed"
            VmPhase.Starting -> if (boots) "Starting" else "Connecting"
            VmPhase.Booting -> if (boots) "Booting" else "Waiting for the agent"
            VmPhase.AgentLate -> "No agent yet"
            is VmPhase.Running -> phase.host ?: "Running"
            is VmPhase.Refused -> "Refused: ${phase.reason}"
            VmPhase.Stopping -> "Stopping"
        }

    /** A sentence, for a screen about the guest's apps rather than the guest. */
    val long: String
        get() = when (phase) {
            VmPhase.Stopped -> if (boots) "The VM is stopped." else "Not connected to this machine."
            is VmPhase.Failed -> if (boots) "The VM failed: ${phase.message}" else "Connecting failed: ${phase.message}"
            VmPhase.Starting, VmPhase.Booting -> if (boots) "The VM is starting." else "Connecting."
            VmPhase.AgentLate -> if (boots) "The guest's agent hasn't answered. pocketnix's console tab shows the boot." else "The agent on this machine can't be reached."
            is VmPhase.Running -> phase.host?.let { "Running on $it" } ?: "Running"
            is VmPhase.Refused -> "The guest's agent refused pocketnix: ${phase.reason}"
            VmPhase.Stopping -> if (boots) "The VM is stopping." else "Disconnecting."
        }
}
