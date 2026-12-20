package dev.nickolaj.pocketnix.core

import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardTest {
    @Test
    fun runSuspendCatchingReturnsSuccess() {
        assertEquals(Result.success(42), runSuspendCatching { 42 })
    }

    @Test
    fun runSuspendCatchingWrapsNonCancellationFailure() {
        val error = IOException("boom")
        val result = runSuspendCatching<Int> { throw error }
        assertTrue(result.isFailure)
        assertSame(error, result.exceptionOrNull())
    }

    @Test(expected = CancellationException::class)
    fun runSuspendCatchingRethrowsCancellation() {
        runSuspendCatching { throw CancellationException("cancelled") }
    }
}
