package dev.nickolaj.pocketnix.core

/**
 * A guest as every status surface tells it: its [phase], and whether this phone [boots] it or only connects to it, which
 * decides the words. [unset] is of the phone's own VM: it has no disk yet, or the phone can't run one. [settingUp] is of
 * that too: its disk is on its way. [failure] is why the last dial of a machine failed, whose message a [VmPhase.Failed]
 * has too.
 */
data class GuestStatus(val phase: VmPhase, val boots: Boolean, val unset: Boolean = false, val settingUp: Boolean = false, val failure: LinkFailure? = null) {
    /** The state in a word or two, the same on every surface. */
    val short: String
        get() = when (phase) {
            VmPhase.Stopped -> if (!boots) {
                "Disconnected"
            } else if (settingUp) {
                "Setting up"
            } else if (unset) {
                "Not set up"
            } else {
                "Stopped"
            }

            is VmPhase.Failed -> "Failed"

            VmPhase.Starting -> if (boots) "Starting" else "Connecting"

            VmPhase.Booting -> if (boots) "Booting" else "Connecting"

            // A machine is dialled again by itself.
            VmPhase.Lost -> if (boots) "Not answering" else "Connecting"

            VmPhase.AgentLate -> "Not answering"

            is VmPhase.Running -> if (boots) "Running" else "Connected"

            is VmPhase.Refused -> "Refused"

            VmPhase.Stopping -> if (boots) "Stopping" else "Disconnecting"
        }

    /** [short] and, where there is one, the reason in a few words, for a line in a list. */
    val line: String
        get() {
            val why = when (phase) {
                is VmPhase.Failed -> failure?.short ?: phase.message
                is VmPhase.Refused -> phase.reason
                VmPhase.Lost -> if (boots) SEE_CONSOLE else null
                VmPhase.AgentLate -> if (boots) SEE_CONSOLE else failure?.short
                else -> null
            }
            return if (why == null) short else "$short: $why"
        }

    /** [short] and, where there is one, the reason in full. */
    val withReason: String
        get() = when (phase) {
            is VmPhase.Failed -> "$short: ${phase.message}"
            is VmPhase.Refused -> "$short: ${phase.reason}"
            else -> short
        }

    /** A sentence, for a screen about the guest's apps rather than the guest. */
    val long: String
        get() = when (phase) {
            VmPhase.Stopped -> if (!boots) {
                "Not connected to this machine."
            } else if (settingUp) {
                "The VM is being set up."
            } else if (unset) {
                "The VM isn't set up."
            } else {
                "The VM is stopped."
            }

            is VmPhase.Failed -> if (boots) "The VM failed: ${phase.message}" else "Connecting failed: ${phase.message}"

            VmPhase.Starting, VmPhase.Booting -> if (boots) "The VM is starting." else "Connecting."

            VmPhase.Lost -> if (boots) VM_SILENT else "Connecting."

            VmPhase.AgentLate -> if (boots) VM_SILENT else "The agent on this machine isn't answering."

            is VmPhase.Running -> short

            is VmPhase.Refused -> if (boots) "The VM refused pocketnix: ${phase.reason}" else "The agent on this machine refused pocketnix: ${phase.reason}"

            VmPhase.Stopping -> if (boots) "The VM is stopping." else "Disconnecting."
        }

    /** Goes with [short]: one word never has two colours. */
    val light: Light
        get() = when (phase) {
            VmPhase.Stopped -> Light.OFF
            VmPhase.Starting, VmPhase.Booting, VmPhase.Stopping -> Light.BUSY
            is VmPhase.Running -> Light.ON
            VmPhase.Lost -> if (boots) Light.FAILED else Light.BUSY
            VmPhase.AgentLate, is VmPhase.Refused, is VmPhase.Failed -> Light.FAILED
        }

    private companion object {
        const val SEE_CONSOLE = "see the console"
        const val VM_SILENT = "The VM isn't answering. The console shows what it's doing."
    }
}

/** The dot beside a guest's name: a colour for each group of states. */
enum class Light { OFF, BUSY, ON, FAILED }
