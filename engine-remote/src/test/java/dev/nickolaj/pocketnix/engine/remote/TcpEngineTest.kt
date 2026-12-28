package dev.nickolaj.pocketnix.engine.remote

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.LinkFailure
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmSettings
import java.io.IOException
import java.net.ServerSocket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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

    private val agent = GuestStore.tcpRecord("127.0.0.1", ServerSocket(0).use { it.localPort })
    private val noKeys = SshKeys { error("plain TCP takes no key") }

    @Test
    fun aReleaseBuildCantWatchATcpAgent() {
        assertNull(watchDialer(agent, debug = false, noKeys, {}, {}))
    }

    @Test
    fun aWatchSaysWhatItsDialFound() {
        val found = mutableListOf<LinkFailure?>()
        val d = watchDialer(agent, debug = true, noKeys, found::add) { error("fatal: $it") }!!
        assertThrows(IOException::class.java) { d.dial() }
        assertTrue("$found", "${agent.port}" in found.last()!!.message)
        ServerSocket(agent.port).use { d.dial().close() }
        assertNull(found.last())
    }
}
