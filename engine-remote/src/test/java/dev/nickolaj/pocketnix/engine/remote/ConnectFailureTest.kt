package dev.nickolaj.pocketnix.engine.remote

import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.HostKeyRefusal
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import javax.net.SocketFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectFailureTest {
    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.SSH, "10.0.2.2", 2397, "me", "", null)

    private val keys = SshKeys { SshIdentity(KeyPairGenerator.getInstance("EC").generateKeyPair(), "ec") }

    private fun of(e: IOException) = connectFailure(desk, e)

    /** As Android words them. */
    @Test
    fun theUsualCausesAreAFewWords() {
        val dialing = "failed to connect to /10.0.2.2 (port 2397) from /10.0.2.16 (port 51720) after 15000ms"
        val causes = mapOf(
            ConnectException("$dialing: isConnected failed: ECONNREFUSED (Connection refused)") to "connection refused",
            SocketTimeoutException(dialing) to "no answer",
            ConnectException("$dialing: isConnected failed: ETIMEDOUT (Connection timed out)") to "no answer",
            NoRouteToHostException("$dialing: isConnected failed: EHOSTUNREACH (No route to host)") to "host unreachable",
            ConnectException("$dialing: connect failed: ENETUNREACH (Network is unreachable)") to "network unreachable"
        )
        for ((e, words) in causes) {
            assertEquals(words, of(e).short)
            assertEquals("Can't reach Desk at 10.0.2.2:2397: $words", of(e).message)
            assertEquals("whole, for a report", e.message, of(e).cause)
        }
    }

    /** What Java says of one is the name alone. */
    @Test
    fun aNameNobodyKnowsHasNoOtherCause() {
        val f = of(UnknownHostException("desk.lan"))
        assertEquals("Can't reach Desk at 10.0.2.2:2397: name not found", f.message)
        assertNull(f.cause)
    }

    /** As a machine does whose system runs on with nothing else in it. */
    @Test(timeout = 10_000)
    fun aMachineThatTakesTheConnectionAndSaysNothingGivesNoAnswer() {
        ServerSocket(0).use { silent ->
            val dialer = SshDialer(desk.copy(host = "127.0.0.1", port = silent.localPort), keys, SocketFactory.getDefault(), timeoutMs = 100, onFatal = {})
            assertEquals("no answer", of(assertThrows(IOException::class.java) { dialer.connect() }).short)
        }
    }

    @Test
    fun aKeyThePhoneCantUseIsNotTheMachinesFault() {
        val f = of(NoClientKey("the app's SSH key: Keystore busy", GeneralSecurityException()))
        assertEquals("This phone's SSH key can't be used right now.", f.message)
        assertEquals("the app's SSH key: Keystore busy", f.cause)
    }

    @Test
    fun anyOtherIsToldAsTheSystemPutsIt() {
        val f = of(IOException("Bad file descriptor"))
        assertEquals("Can't reach Desk at 10.0.2.2:2397: Bad file descriptor", f.message)
        assertNull("told already", f.cause)
    }

    /** The first is what a machine is called until someone names it. */
    @Test
    fun anAddressForANameIsSaidOnce() {
        for (name in listOf("10.0.2.2:2397", "10.0.2.2")) {
            assertEquals("Can't reach 10.0.2.2:2397: no answer", connectFailure(desk.copy(name = name), SocketTimeoutException("timed out")).message)
        }
    }

    /** Two machines can share an address, and even a port one after the other. */
    @Test
    fun everyFailureNamesTheMachine() {
        val refusals = listOf(null, "SHA256:old").map { HostKeyRefused(HostKeyRefusal("desk", "10.0.2.2", 2397, it, "SHA256:new")) }
        val others = listOf(KeyNotAuthorized(IOException("publickey")), NoSocketAnswer("it didn't answer in time"), IOException("reset"))
        for (f in (refusals + others).map(::of) + refusals.map { watchRefusal(desk, it) }) assertTrue(f.message, "Desk" in f.message)
    }

    @Test
    fun whatNeedsThePersonIsShortInAList() {
        fun refused(pinned: String?) = of(HostKeyRefused(HostKeyRefusal("desk", "10.0.2.2", 2397, pinned, "SHA256:new")))
        assertEquals("host key not confirmed", refused(null).short)
        assertTrue(refused(null).message, "SHA256:new" in refused(null).message)
        assertEquals("host key changed", refused("SHA256:old").short)
        val key = of(KeyNotAuthorized(IOException("publickey")))
        assertEquals("it refused the app's SSH key", key.short)
        assertTrue(key.message, "authorized_keys" in key.message)
    }
}
