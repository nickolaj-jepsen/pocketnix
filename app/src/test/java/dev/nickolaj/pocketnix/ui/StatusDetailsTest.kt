package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.LinkFailure
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.engine.Launched
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class StatusDetailsTest {
    private val phone = GuestRecord.Local("phone", "avf")
    private val launched = Launched(gpu = "gfxstream", gpuAsked = true, gpuRefused = false, guestRam = true, virtioSnd = false, memoryMb = 4096, cpus = 0)
    private val desktop = GuestRecord.Remote("d1", "desktop", GuestRecord.Transport.SSH, "10.0.0.2", 22, "alice", "", null)

    @Test
    fun aFailureIsShownWhole() {
        val message = "crosvm exited: " + "x".repeat(200)
        val rows = statusDetails(StatusFacts(phone, GuestStatus(VmPhase.Failed(message), boots = true), "avf", ControlChannel.Link.Down)).toMap()
        assertEquals("Failed: $message", rows["State"])
        assertEquals("not connected", rows["Agent"])
    }

    @Test
    fun aMachineOutOfReachHasTheSystemsWordsForAReport() {
        val failure = LinkFailure("Can't reach 10.0.0.2:22: connection refused", "connection refused", "isConnected failed: ECONNREFUSED (Connection refused)")
        val rows = statusDetails(StatusFacts(desktop, GuestStatus(VmPhase.Failed(failure.message), boots = false, failure = failure), "ssh", ControlChannel.Link.Down)).toMap()
        assertEquals("Failed: Can't reach 10.0.0.2:22: connection refused", rows["State"])
        assertEquals("isConnected failed: ECONNREFUSED (Connection refused)", rows["Cause"])
    }

    @Test
    fun aRunningLocalGuestSaysWhatItRunsOn() {
        val rows = statusDetails(
            StatusFacts(
                phone,
                GuestStatus(VmPhase.Running("phone"), boots = true),
                "avf",
                ControlChannel.Link.Up("0.9.0"),
                launched = launched,
                agentUpMs = 3_723_000
            )
        ).toMap()
        assertEquals("this phone, under AVF", rows["Where"])
        assertEquals("connected, version 0.9.0", rows["Agent"])
        assertEquals("1h 2m", rows["Up for"])
        assertEquals("4096 MB", rows["Memory"])
        assertEquals("all of the phone's", rows["Cores"])
        assertEquals("gfxstream", rows["GPU"])
    }

    @Test
    fun aStoppedVmRunsOnNothing() {
        fun rows(phase: VmPhase) = statusDetails(StatusFacts(phone, GuestStatus(phase, boots = true), "avf", ControlChannel.Link.Down, launched = launched)).toMap()
        assertFalse(rows(VmPhase.Stopped).toString(), "Memory" in rows(VmPhase.Stopped))
        assertEquals("what it failed with stays", "4096 MB", rows(VmPhase.Failed("crash"))["Memory"])
    }

    @Test
    fun aRemoteSaysWhereAndHowLongItsConnected() {
        val rows = statusDetails(StatusFacts(desktop, GuestStatus(VmPhase.Running("desktop"), boots = false), "remote", ControlChannel.Link.Up("0.9.0"), agentUpMs = 60_000)).toMap()
        assertEquals("desktop", rows["Host"])
        assertEquals("which needn't say that again", "Connected", rows["State"])
        assertEquals("alice@10.0.0.2:22 over ssh", rows["Where"])
        assertEquals("1m 0s", rows["Connected for"])
        assertFalse(rows.toString(), "Memory" in rows)
    }

    @Test
    fun underAnHourCountsSeconds() {
        assertEquals("0m 5s", duration(5_400))
        assertEquals("12m 0s", duration(720_000))
    }

    @Test
    fun theReportIsALinePerRow() {
        assertEquals("Host: phone\nState: Stopped", statusReport(listOf("Host" to "phone", "State" to "Stopped")))
    }
}
