package dev.nickolaj.pocketnix

import android.app.job.JobService
import dev.nickolaj.pocketnix.agent.GuestJob
import dev.nickolaj.pocketnix.agent.HostState
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestRecord
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the guest's jobs are due, the Android jobs made of that, and what of them the app keeps. */
class JobPlanTest {
    private val now = 1_800_000_000_000
    private val minute = 60_000L
    private val hour = 3_600_000L
    private val daily = GuestJob("backup", charging = true, unmetered = true, intervalMs = 86_400_000, limitMs = 3_600_000)

    @Test
    fun aNewJobIsDueNow() {
        assertEquals(now, dueAt(daily, null, now))
    }

    @Test
    fun aRunWaitsItsInterval() {
        assertEquals(now + 23 * hour, dueAt(daily, JobRecord(now - hour), now))
        assertEquals("overdue", now - hour, dueAt(daily, JobRecord(now - 25 * hour), now))
    }

    @Test
    fun triesBackOffUpToTheInterval() {
        fun wait(tries: Int, job: GuestJob = daily) = dueAt(job, JobRecord(now, tries), now) - now
        assertEquals(listOf(15 * minute, 30 * minute, hour, 2 * hour, 4 * hour, 8 * hour, 8 * hour), (1..7).map { wait(it) })
        assertEquals("however many", 8 * hour, wait(Int.MAX_VALUE))
        val often = daily.copy(intervalMs = 20 * minute)
        assertEquals(listOf(15 * minute, 20 * minute, 20 * minute), (1..3).map { wait(it, often) })
    }

    @Test
    fun aClockSetBackIsNotOverdueForever() {
        val records = mapOf("backup" to JobRecord(now + 9000 * hour, run = JobRecord.Run("r1", 0, true)), "sync" to JobRecord(now - hour, tries = 2))
        assertEquals("not at once either", now + 24 * hour, dueAt(daily, records["backup"], now))

        val settled = records.settled(now)
        assertEquals("the rest of it stays", records.getValue("backup").copy(last = now), settled["backup"])
        assertEquals(records["sync"], settled["sync"])
        assertEquals("the wait runs down", now + 24 * hour, dueAt(daily, settled["backup"], now + 10 * hour))
    }

    @Test
    fun oneAndroidJobPerConditionSet() {
        val jobs = listOf(
            daily,
            daily.copy(name = "photos"),
            daily.copy(name = "mail", charging = false),
            daily.copy(name = "index", unmetered = false),
            daily.copy(name = "ping", charging = false, unmetered = false)
        )
        val records = mapOf(
            "backup" to JobRecord(now - 4 * hour),
            "photos" to JobRecord(now - 20 * hour),
            "mail" to JobRecord(now - 100 * hour),
            "index" to JobRecord(now, tries = 1)
        )
        assertEquals(
            listOf(
                PhoneJob(0, charging = false, unmetered = false, delayMs = 0),
                PhoneJob(1, charging = true, unmetered = false, delayMs = 15 * minute),
                PhoneJob(2, charging = false, unmetered = true, delayMs = 0),
                PhoneJob(3, charging = true, unmetered = true, delayMs = 4 * hour)
            ),
            plan(jobs, records, now)
        )
        assertEquals(emptyList<PhoneJob>(), plan(emptyList(), records, now))
    }

    @Test
    fun aJobHoldsOnlyOnItsOwnTerms() {
        val phone = HostState("UTC", online = true, metered = false, charging = true, batteryLow = false, powerSave = false)
        assertTrue(daily.holds(phone))
        assertFalse(daily.holds(phone.copy(charging = false)))
        assertFalse(daily.holds(phone.copy(metered = true)))
        assertFalse("a network that isn't there", daily.holds(phone.copy(online = false)))
        assertTrue(daily.copy(charging = false).holds(phone.copy(charging = false)))
        assertTrue(daily.copy(unmetered = false).holds(phone.copy(online = false, metered = true)))
    }

    private val context = FakeContext(Files.createTempDirectory("job-plan").toFile())
    private val local = GuestRecord.Local("phone", "avf")
    private val settings = Settings(context, local, KnobInputs(AppInfo("1.0", false), emptySet()))

    private fun nextProcess() = Settings(context, local, KnobInputs(AppInfo("1.0", false), emptySet()))

    @Test
    fun theJobsAndTheirRecordsOutlastTheProcess() {
        assertEquals(emptyList<GuestJob>(), settings.guestJobs)
        assertEquals(emptyMap<String, JobRecord>(), settings.jobRecords)
        assertEquals(emptySet<String>(), settings.jobsDeclined)

        val jobs = listOf(daily, daily.copy(name = "ping", charging = false, unmetered = false, intervalMs = 900_000))
        val records = mapOf("backup" to JobRecord(now, 0, JobRecord.Run("r1", 3, powerOff = true)), "ping" to JobRecord(now - hour, 2))
        settings.guestJobs = jobs
        settings.jobsDeclined = setOf("backup")
        assertTrue(settings.keepJobRecords(records))
        assertEquals(jobs, nextProcess().guestJobs)
        assertEquals(records, nextProcess().jobRecords)
        assertEquals(setOf("backup"), nextProcess().jobsDeclined)
    }

    @Test
    fun aRecordThatWouldntOutlastACrashSaysSo() {
        context.commitsFail = true
        assertFalse(settings.keepJobRecords(mapOf("backup" to JobRecord(now))))
    }

    @Test
    fun anotherDiskHasNoneOfThem() {
        settings.guestJobs = listOf(daily)
        settings.keepJobRecords(mapOf("backup" to JobRecord(now)))
        settings.forgetConfig()
        assertEquals(emptyList<GuestJob>(), settings.guestJobs)
        assertEquals(emptyMap<String, JobRecord>(), settings.jobRecords)
    }

    @Test
    fun anotherGuestHasItsOwn() {
        settings.guestJobs = listOf(daily)
        val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "desk.lan", 9100, "", "", null)
        val remote = settings.of(desk)
        assertEquals(emptyList<GuestJob>(), remote.guestJobs)
        remote.guestJobs = emptyList()
        assertEquals(listOf(daily), settings.guestJobs)
    }

    @Test
    fun whatCantBeReadBackIsLeftOut() {
        val prefs = SharedKnobPrefs(context.getSharedPreferences(Settings.PREFS, 0))
        for (key in listOf("guestJobs", "jobRecords", "jobsDeclined")) prefs.write(key, "not JSON")
        assertEquals(emptyList<GuestJob>(), settings.guestJobs)
        assertEquals(emptyMap<String, JobRecord>(), settings.jobRecords)
        assertEquals(emptySet<String>(), settings.jobsDeclined)

        prefs.write("jobRecords", """{"backup":{"last":"x"},"sync":7,"ping":{"last":5,"tries":1}}""")
        assertEquals(mapOf("ping" to JobRecord(5, 1)), settings.jobRecords)
    }

    @Test
    fun aPhoneWithoutASchedulerAllowsAndKeepsNothing() {
        val phone = AndroidPhoneJobs(context, JobService::class.java)
        phone.schedule(listOf(PhoneJob(0, charging = false, unmetered = false, delayMs = 0)))
        assertFalse(phone.allowed)
        assertEquals(emptySet<Int>(), phone.scheduled())
    }
}
