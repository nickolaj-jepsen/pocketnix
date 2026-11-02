package dev.nickolaj.pocketnix.managed

import org.junit.Assert.assertFalse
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
}
