package dev.nickolaj.pocketnix.engine.remote

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TcpEngineTest {
    @Test
    fun aTcpAgentHasNoPowerBootMenuOrLocalDisk() {
        val c = TcpEngine("127.0.0.1", 9100).capabilities
        assertFalse(c.power)
        assertFalse(c.bootMenu)
        assertFalse(c.localDisk)
    }

    @Test
    fun aTcpAgentIsUpWhenStartReturns() {
        val e = TcpEngine("127.0.0.1", 9100)
        e.start({ VmSettings(memoryMb = 512, cpus = 1, network = false) }, ConsoleLog())
        assertEquals(VmState.Running, e.state.value)
    }

    @Test
    fun aTcpAgentNeedsNothing() {
        assertEquals(emptyList<Any>(), TcpEngine("127.0.0.1", 9100).requirements(ContextWrapper(null)))
    }
}
