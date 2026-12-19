package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.Checkpoints
import dev.nickolaj.pocketnix.Checkpoints.Room
import dev.nickolaj.pocketnix.Checkpoints.State
import dev.nickolaj.pocketnix.Checkpoints.Work
import dev.nickolaj.pocketnix.engine.disk.Checkpoint.Taken
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the checkpoint dialog says and offers in each state. */
class CheckpointTextTest {
    private val gib = 1L shl 30
    private val room = Room(needed = 10 * gib, free = 21 * gib)

    private fun text(state: State, room: Room? = this.room, up: Boolean = false, blocked: String? = null) = checkpointText(state, room, up, blocked) { "14:02" }

    private val CheckpointText.all get() = paragraphs.joinToString("\n")

    @Test
    fun withRoomOneCanBeMade() {
        val t = text(State())
        assertTrue(t.make && t.canMake)
        assertFalse(t.decide)
        assertTrue(t.all, "10.0" in t.all && "21.0" in t.all)
    }

    @Test
    fun withoutRoomOrWhileBlockedItSaysWhyNot() {
        val full = text(State(), Room(needed = 10 * gib, free = 2 * gib))
        assertTrue(full.make)
        assertFalse(full.canMake)
        assertTrue("more than the numbers", full.paragraphs.size > text(State()).paragraphs.size)
        val blocked = text(State(), blocked = "A setup is under way.")
        assertFalse(blocked.canMake)
        assertTrue("A setup is under way." in blocked.paragraphs)
        assertFalse("not before the room is known", text(State(), room = null).canMake)
    }

    @Test
    fun aVmThatsUpShutsDownFirst() {
        for (state in listOf(State(), State(taken = Taken(0, gib)))) {
            assertEquals(1, (text(state, up = true).paragraphs - text(state, up = false).paragraphs.toSet()).size)
        }
    }

    @Test
    fun aCheckpointCanBeKeptOrDiscarded() {
        val t = text(State(taken = Taken(0, 9 * gib)))
        assertTrue(t.decide)
        assertFalse(t.make)
        assertTrue(t.all, "14:02" in t.all && "9.0" in t.all)
    }

    @Test
    fun nothingIsOfferedWhileOneIsWorkedOn() {
        for (work in listOf(Work.Stopping, Work.Copying(5), Work.Discarding, Work.Deleting)) {
            val t = text(State(taken = Taken(0, gib), work = work))
            assertFalse("$work", t.make || t.decide)
        }
    }

    @Test
    fun anotherDaysTimeHasItsDate() {
        val utc = ZoneId.of("UTC")
        // 2026-12-17 14:02 and 23:59, and 2026-12-18 00:01.
        val at = 1_797_516_120_000
        assertEquals("14:02", checkpointTime(at, 1_797_551_940_000, utc, Locale.US))
        assertEquals("17 Dec 14:02", checkpointTime(at, 1_797_552_060_000, utc, Locale.US))
    }
}
