package dev.nickolaj.pocketnix.engine.remote

import android.content.Context
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.VmSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What reaches [record]'s agent. Plain TCP is for [debug] builds only. */
fun remoteEngine(record: GuestRecord.Remote, debug: Boolean): VmEngine = when (record.transport) {
    GuestRecord.Transport.TCP -> if (debug) {
        TcpEngine(record.host, record.port)
    } else {
        UnreachableEngine(TcpEngine.ID, Requirement("remote.tcp", false, "Only debug builds can reach an agent over plain TCP."))
    }

    GuestRecord.Transport.SSH -> UnreachableEngine(SSH_ID, Requirement(SSH_REQUIREMENT, false, "This build can't reach a machine over SSH yet."))
}

/** [Requirement.id] of an SSH record while this build has no SSH engine. */
const val SSH_REQUIREMENT = "remote.ssh"
private const val SSH_ID = "ssh"

/** A record this build has no way to reach: it says so through [requirement], and a start fails. */
class UnreachableEngine(override val id: String, private val requirement: Requirement) : VmEngine {
    private val _state = MutableStateFlow<VmState>(VmState.Stopped)
    override val state: StateFlow<VmState> = _state.asStateFlow()
    override val capabilities = EngineCapabilities.REMOTE
    override val dialer: AgentDialer? = null

    override fun requirements(context: Context): List<Requirement> = listOf(requirement)

    override fun start(settings: () -> VmSettings, console: ConsoleLog) {
        _state.value = VmState.Failed(requirement.fix)
    }

    override fun forceStop() {
        _state.value = VmState.Stopped
    }
}
