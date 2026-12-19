package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.GuestJob
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.service.vmNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the user reads of the jobs nobody watched. */
class JobNoticesTest {
    private val backup = GuestJob("backup", charging = true, unmetered = true, intervalMs = 86_400_000, limitMs = 3_600_000)

    @Test
    fun onlyWhatNeedsTheUserMakesASound() {
        val quiet = listOf(JobEnd.Done, JobEnd.Interrupted(backup))
        val loud = listOf(JobEnd.Failed(emptyList()), JobEnd.Overrun(emptyList()), JobEnd.CutOff, JobEnd.NotStarted("no"))
        assertEquals(quiet, (quiet + loud).filter { jobNotice("backup", it)!!.low })
        assertNull(jobNotice("backup", JobEnd.Gone))
    }

    /** The last one may still be there, unread: only the same news again is no news. */
    @Test
    fun aFailureIsHeardOverTheLastNightsNotice() {
        val failed = jobNotice("backup", JobEnd.Failed(emptyList()))!!
        val stuck = jobNotice("backup", JobEnd.NotStarted("no"))!!
        assertTrue(failed.alerts(null))
        assertTrue(failed.alerts("backup finished"))
        assertTrue(stuck.alerts("backup failed"))
        assertFalse("tried again all night", stuck.alerts("backup couldn't start"))
    }

    @Test
    fun aFailureShowsItsLog() {
        assertEquals("no space\nleft", jobNotice("backup", JobEnd.Failed(listOf("no space", "left")))!!.text)
        assertEquals("backup failed", jobNotice("backup", JobEnd.Failed(emptyList()))!!.title)
    }

    /** The end of a log says what went wrong, and the guest wrote it. */
    @Test
    fun aLongOrDisguisedLogIsTamed() {
        val text = jobNotice("backup", JobEnd.Failed(listOf("a".repeat(10_000), "the end\u202Eoops")))!!.text
        assertTrue(text.length <= 4_000)
        assertTrue(text.endsWith("oops"))
        assertFalse('\u202E' in text)
    }

    @Test
    fun anInterruptedJobSaysWhatItWaitsFor() {
        assertEquals("It runs again when the phone is charging and on an unmetered network.", jobNotice("backup", JobEnd.Interrupted(backup))!!.text)
        assertEquals("It runs again when the phone is charging.", jobNotice("backup", JobEnd.Interrupted(backup.copy(unmetered = false)))!!.text)
    }

    private val local = GuestRecord.Local("phone", "avf")
    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "desk.lan", 9100, "", "", null)

    @Test
    fun theServicesNoticeNamesTheJobAndStays() {
        val off = vmNotice(local, GuestStatus(VmPhase.Stopped, boots = true), VmState.Stopped, "phone", job = "job backup")
        assertFalse("before the boot and after the stop", off.off)
        assertTrue(off.text, "job backup" in off.text)
        val behind = vmNotice(desk, GuestStatus(VmPhase.Stopped, boots = false), VmState.Running, "phone", localKeepsItself = true, job = "job backup")
        assertFalse(behind.off)
        assertTrue(behind.text, "job backup on phone" in behind.text)
        val itself = vmNotice(local, GuestStatus(VmPhase.Booting, boots = true), VmState.Running, "phone", localKeepsItself = true, job = "job backup")
        assertEquals("Running the job backup", itself.text)
    }
}
