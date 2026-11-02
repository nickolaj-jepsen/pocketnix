package dev.nickolaj.pocketnix.core

sealed interface VmState {
    data object Stopped : VmState
    data object Starting : VmState

    /** The hypervisor runs the guest; the agent may not be up yet. */
    data object Running : VmState
    data class Failed(val message: String) : VmState
}
