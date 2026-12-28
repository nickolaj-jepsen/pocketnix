package dev.nickolaj.pocketnix.engine.remote

import android.content.Context
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.HostKeyChecking
import dev.nickolaj.pocketnix.core.HostKeyRefusal
import dev.nickolaj.pocketnix.core.LinkFailure
import dev.nickolaj.pocketnix.core.RemoteLinkStatus
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.VmSettings
import java.io.IOException
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * "The VM" is an agent on another machine, over SSH: each stream one channel on
 * one connection. [state] is Running from the first connection until a stop; a
 * dropped connection shows as the control link going down, and is made again by
 * the next dial. A host key that isn't [record]'s pin, or a refused client key, ends
 * it in Failed, the former also in [refusedHostKey].
 *
 * Nothing here does I/O on the caller's thread.
 */
class SshEngine(
    private val record: GuestRecord.Remote,
    private val keys: SshKeys,
    private val socketFactory: SocketFactory = SocketFactory.getDefault(),
    /** How long a connect, or a wait on the machine's answer, may take. */
    private val timeoutMs: Int = SSH_TIMEOUT_MS,
    /** What a record with no socket path asks the machine. */
    private val socketQuestion: String = SOCKET_QUESTION
) : VmEngine,
    HostKeyChecking,
    RemoteLinkStatus {
    private val _state = MutableStateFlow<VmState>(VmState.Stopped)
    override val state: StateFlow<VmState> = _state.asStateFlow()
    override val id = ID
    override val capabilities = EngineCapabilities.REMOTE
    override val agentLateMs = REMOTE_AGENT_LATE_MS

    private val _dialFailure = MutableStateFlow<LinkFailure?>(null)
    override val dialFailure: StateFlow<LinkFailure?> = _dialFailure.asStateFlow()

    private val _keyRefused = MutableStateFlow(false)
    override val keyRefused: StateFlow<Boolean> = _keyRefused.asStateFlow()

    private val _refusedHostKey = MutableStateFlow<HostKeyRefusal?>(null)
    override val refusedHostKey: StateFlow<HostKeyRefusal?> = _refusedHostKey.asStateFlow()

    private var current: SshDialer? = null

    override fun requirements(context: Context): List<Requirement> = emptyList()

    override val dialer: AgentDialer?
        @Synchronized get() = current.takeIf { _state.value == VmState.Running }

    @Synchronized
    override fun start(settings: () -> VmSettings, console: ConsoleLog) {
        current?.close()
        lateinit var d: SshDialer
        d = SshDialer(record, keys, socketFactory, timeoutMs, { failed(d, it) }, { failure -> dialed(d, failure) }, socketQuestion)
        current = d
        _refusedHostKey.value = null
        _dialFailure.value = null
        _keyRefused.value = false
        _state.value = VmState.Starting
        thread(name = "ssh-connect", isDaemon = true) {
            try {
                d.connect()
                connected(d)
            } catch (e: IOException) {
                failed(d, e)
            } catch (e: RuntimeException) {
                failed(d, IOException("connecting: $e", e))
            }
        }
    }

    @Synchronized
    private fun connected(d: SshDialer) {
        if (current === d) _state.value = VmState.Running
    }

    @Synchronized
    private fun dialed(d: SshDialer, failure: LinkFailure?) {
        if (current === d) _dialFailure.value = failure
    }

    @Synchronized
    private fun failed(d: SshDialer, e: IOException) {
        if (current !== d) return
        d.close()
        current = null
        if (e is HostKeyRefused) _refusedHostKey.value = e.refusal
        _keyRefused.value = e is KeyNotAuthorized
        val failure = connectFailure(record, e)
        // Before the state, which is told with it.
        _dialFailure.value = failure
        _state.value = VmState.Failed(failure.message)
    }

    @Synchronized
    override fun forceStop() {
        current?.close()
        current = null
        _dialFailure.value = null
        _state.value = VmState.Stopped
    }

    companion object {
        const val ID = "ssh"
    }
}
