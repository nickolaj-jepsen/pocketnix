package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostTrailTest {
    private val one = Focus.On(ColumnId(1))
    private val two = Focus.On(ColumnId(2))
    private val phone = Spot("phone", one)
    private val desk = Spot("desk", one)
    private val hosts = HostTrail()

    /** From [phone] to page [at] of the desk, where the person then does something. */
    private fun toTheDesk(at: Focus = one) {
        hosts.left(phone)
        hosts.landed(at)
        hosts.acted()
    }

    @Test
    fun backReturnsToTheHostThePersonCameFrom() {
        assertNull(hosts.back(one, before = null))
        toTheDesk()
        assertEquals("ahead of the desk's own pages", phone, hosts.back(one, before = two))
    }

    @Test
    fun backGoesThroughThePagesUsedSinceFirst() {
        toTheDesk(at = one)
        hosts.landed(two)
        assertNull(hosts.back(two, before = one))
        hosts.landed(one)
        assertEquals(phone, hosts.back(one, before = null))
    }

    @Test
    fun backStillReturnsOnceThePageOfTheSwitchIsClosed() {
        toTheDesk(at = one)
        hosts.landed(two)
        assertEquals(phone, hosts.back(two, before = null))
    }

    @Test
    fun aBackLeavesNothingToComeBackToButCountsAsUse() {
        toTheDesk()
        hosts.returns {
            hosts.left(desk)
            true
        }
        hosts.landed(one)
        assertNull(hosts.back(one, before = null))
        assertEquals(desk, hosts.lastUsed())
    }

    @Test
    fun aRefusedBackCanBeTriedAgain() {
        toTheDesk()
        hosts.returns { false }
        assertEquals(phone, hosts.back(one, before = null))
        hosts.left(desk)
        assertEquals("the next switch is no Back", desk, hosts.back(one, before = null))
    }

    @Test
    fun theWindowOfANotificationIsWhatTheSwitchWasFor() {
        hosts.left(phone)
        // The host comes in on its own page first.
        hosts.landed(one)
        hosts.landed(two)
        hosts.acted()
        assertEquals(phone, hosts.back(two, before = one))
        assertEquals(phone, hosts.lastUsed())
    }

    @Test
    fun thePageUsedLastIsOnTheOtherHostUntilAnotherIsUsedHere() {
        toTheDesk(at = one)
        assertEquals(phone, hosts.lastUsed())
        hosts.landed(two)
        assertNull(hosts.lastUsed())
        hosts.landed(one)
        assertNull(hosts.lastUsed())
    }

    @Test
    fun lookingAtAnotherHostInTheOverviewIsNoSwitch() {
        hosts.opened(phone)
        assertEquals(phone, hosts.origin)
        assertFalse(hosts.closed("phone"))
        assertNull(hosts.origin)
        assertNull(hosts.back(one, before = null))
        assertNull(hosts.lastUsed())
    }

    @Test
    fun anOverviewClosedOnAnotherHostIsASwitchFromWhereItWasOpened() {
        hosts.opened(phone)
        assertTrue(hosts.closed("desk"))
        hosts.landed(two)
        assertEquals(phone, hosts.back(two, before = one))
    }

    @Test
    fun aNotificationThatBringsTheAppForwardLeavesBackToAndroid() {
        toTheDesk()
        hosts.anew()
        assertNull(hosts.back(one, before = null))
        assertEquals(phone, hosts.lastUsed())
    }
}
