package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Test

class BannerRoomTest {
    private var now = 0L
    private val waiting = ArrayList<Pair<Long, Runnable>>()

    /** Each change of the pages' height. */
    private val given = ArrayList<Int>()
    private val room = BannerRoom({ run, ms -> waiting += now + ms to run }, { run -> waiting.removeAll { it.second === run } }, { given += it })

    private fun pass(ms: Long) {
        val end = now + ms
        while (true) {
            val next = waiting.filter { it.first <= end }.minByOrNull { it.first } ?: break
            waiting -= next
            now = next.first
            next.second.run()
        }
        now = end
    }

    @Test
    fun aBannerThatStaysPushesThePagesDownOnce() {
        room.stand(60)
        pass(500)
        assertEquals("not yet: it may go again", emptyList<Int>(), given)
        pass(10_000)
        assertEquals(listOf(60), given)
    }

    /** As at a short drop of the link. */
    @Test
    fun aBannerThatComesAndGoesMovesNothing() {
        repeat(5) {
            room.stand(60)
            pass(1_000)
            room.stand(0)
            pass(10_000)
        }
        assertEquals(emptyList<Int>(), given)
    }

    @Test
    fun aBannerThatIsGoneForAMomentKeepsItsRoom() {
        room.stand(60)
        pass(10_000)
        room.stand(0)
        pass(200)
        room.stand(60)
        pass(10_000)
        assertEquals(listOf(60), given)
        room.stand(0)
        pass(10_000)
        assertEquals(listOf(60, 0), given)
    }

    /** As a banner's way out, on which its frame is there a moment longer than its text. */
    @Test
    fun aBannerThatGoesInStepsGivesItsRoomBackAtOnce() {
        room.stand(60)
        pass(10_000)
        room.stand(16)
        pass(120)
        room.stand(0)
        pass(10_000)
        assertEquals(listOf(60, 0), given)
    }

    /** Its text changed on the way: what stood all the time counts first, the rest once that has stayed too. */
    @Test
    fun aBannerThatGrowsIsFollowed() {
        room.stand(60)
        pass(1_000)
        room.stand(90)
        pass(10_000)
        assertEquals(90, given.last())
    }

    @Test
    fun aBannerThatChangesAllTheTimeStillGetsRoom() {
        repeat(20) {
            room.stand(60)
            pass(400)
            room.stand(90)
            pass(400)
        }
        assertEquals(listOf(60), given)
    }

    /** Its pages open at the height they had, whatever still stands over them from the host before. */
    @Test
    fun eachHostHasItsOwn() {
        room.host = "desk"
        room.stand(60)
        pass(10_000)
        room.host = "phone"
        room.stand(60)
        pass(50)
        room.stand(0)
        pass(10_000)
        assertEquals(listOf(60, 0), given)
        room.host = "desk"
        room.stand(0)
        pass(50)
        room.stand(60)
        pass(10_000)
        assertEquals(listOf(60, 0, 60), given)
    }
}
