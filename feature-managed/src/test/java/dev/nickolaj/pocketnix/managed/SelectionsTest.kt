package dev.nickolaj.pocketnix.managed

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectionsTest {
    @Test
    fun userNamesPass() {
        for (name in listOf("alice", "_svc", "a-b_1", "a".repeat(32))) {
            assertTrue(name, Selections.USER_NAME.matches(name))
        }
    }

    @Test
    fun otherUserNamesFail() {
        for (name in listOf("", "a".repeat(33), "Alice", "1abc", "-x", "a b", "al.ice", "alice\n")) {
            assertFalse(name, Selections.USER_NAME.matches(name))
        }
    }

    @Test
    fun onlyANewGuestKeepsAnOlderGenerationUnasked() {
        assertEquals(1, Selections.forNewGuest("alice", setOf("ssh")).keepGenerations)
        for (stored in listOf("""{"user": "alice", "services": {}}""", """{"user": "alice", "services": {}, "keepGenerations": 0}""")) {
            assertEquals(stored, 0, Selections.of(JSONObject(stored)).keepGenerations)
        }
    }

    @Test
    fun aNewUserNameAndAMeteredNetworkAreAskedAboutAtOnce() {
        val saved = Selections("alice", emptySet())
        assertNull(applyQuestion("alice", saved, saved.copy(services = setOf("ssh")), metered = false))
        val question = applyQuestion("alice", saved, saved.copy(user = "bob"), metered = true).orEmpty()
        for (said in listOf("/home/alice", "metered")) assertTrue(question, said in question)
        assertFalse("metered" in applyQuestion("alice", saved, saved.copy(user = "bob"), metered = false).orEmpty())
    }

    @Test
    fun aNewUserNameIsAskedAboutByWhomTheVmRuns() {
        val alice = Selections("alice", emptySet())
        val bob = alice.copy(user = "bob")
        assertNull("back from a change that wasn't applied", applyQuestion(runs = "alice", saved = bob, wanted = alice, metered = false))
        val third = applyQuestion(runs = "alice", saved = bob, wanted = alice.copy(user = "carol"), metered = false).orEmpty()
        assertTrue(third, "/home/alice" in third && "bob" !in third)
        assertNull("a first rebuild that failed left nobody's home", applyQuestion(runs = "root", saved = alice, wanted = bob, metered = false))
        assertTrue("an older agent doesn't say", "/home/alice" in applyQuestion(runs = null, saved = alice, wanted = bob, metered = false).orEmpty())
    }

    @Test
    fun aSetupThatCannotBeginSaysWhatItWaitsFor() {
        assertNull(setupWaits("alice", freeGb = 100))
        assertTrue("user name" in setupWaits("", freeGb = 100).orEmpty())
        assertTrue("not that there is none", "valid user name" in setupWaits("1abc", freeGb = 100).orEmpty())
        assertTrue("free space" in setupWaits("alice", freeGb = 2).orEmpty())
    }
}
