package dev.nickolaj.pocketnix.provision

import android.content.Context
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.engine.avf.AvfEngine
import dev.nickolaj.pocketnix.engine.remote.TcpEngine
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProvisionGuardTest {
    /** An engine with a disk image, in [state]. */
    private class LocalDisk(override val state: MutableStateFlow<VmState>) : VmEngine {
        override val id = "local-disk"
        override val capabilities = AvfEngine.CAPABILITIES
        override val dialer: AgentDialer? = null

        override fun requirements(context: Context) = emptyList<Requirement>()

        override fun start(settings: () -> VmSettings, console: ConsoleLog) {
            state.value = VmState.Starting
        }

        override fun forceStop() {
            state.value = VmState.Stopped
        }
    }

    @Test
    fun writesAreRefusedWhileALocalDiskEngineRuns() {
        for (s in listOf(VmState.Starting, VmState.Running)) assertTrue("$s", diskInUse(LocalDisk(MutableStateFlow(s))))
        for (s in listOf(VmState.Stopped, VmState.Failed("no disk"))) assertFalse("$s", diskInUse(LocalDisk(MutableStateFlow(s))))
    }

    @Test
    fun writesAreAllowedWhileATcpAgentRuns() {
        val e = TcpEngine("127.0.0.1", 9100)
        e.start({ VmSettings(memoryMb = 512, cpus = 1, network = false) }, ConsoleLog())
        assertEquals(VmState.Running, e.state.value)
        assertFalse(diskInUse(e))
    }
}
