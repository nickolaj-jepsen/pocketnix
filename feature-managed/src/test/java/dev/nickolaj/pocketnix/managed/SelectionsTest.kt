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
        assertNull(applyQuestion(saved, saved.copy(services = setOf("ssh")), metered = false))
        val question = applyQuestion(saved, saved.copy(user = "bob"), metered = true).orEmpty()
        for (said in listOf("/home/alice", "metered")) assertTrue(question, said in question)
        assertFalse("metered" in applyQuestion(saved, saved.copy(user = "bob"), metered = false).orEmpty())
    }

    @Test
    fun aSetupThatCannotBeginSaysWhatItWaitsFor() {
        assertNull(setupWaits("alice", freeGb = 100))
        assertTrue("user name" in setupWaits("", freeGb = 100).orEmpty())
        assertTrue("user name" in setupWaits("1abc", freeGb = 100).orEmpty())
        assertTrue("free space" in setupWaits("alice", freeGb = 2).orEmpty())
    }
}
