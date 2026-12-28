package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.agent.Updates
import dev.nickolaj.pocketnix.managed.Failure
import dev.nickolaj.pocketnix.managed.Work
import dev.nickolaj.pocketnix.managed.updatesBanner
import org.junit.Assert.assertTrue
import org.junit.Test

class BannersTest {
    /** One cut off sooner stands beside its buttons however narrow they leave it. */
    @Test
    fun whyChoicesArentAppliedCanGetTooLongForTheButtonsBeside() {
        val idle = Updates(emptyList(), "idle", 0, "", "", null, null, 0, null, emptyList(), emptyList())
        val b = updatesBanner(managed = true, idle, failures = mapOf(Work.CHOICES to Failure("no space left on device")))!!
        assertTrue("${b.maxLines} lines", b.maxLines > LINES_BESIDE)
    }
}
