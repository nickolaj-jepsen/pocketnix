package dev.nickolaj.pocketnix.vmproc

import dev.nickolaj.pocketnix.core.VmState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** When the VM's process ends, on a clock that each look at the disk moves on. */
class HostLifeTest {
    private val state = MutableStateFlow<VmState>(VmState.Stopped)
    private var now = 0L
    private var diskHeld = false

    /** What happens as the process looks whether it's done, by how many looks came before. */
    private val happens = HashMap<Int, () -> Unit>()
    private var looks = 0

    private val life: HostLife = HostLife(
        state,
        {
            happens[looks++]?.invoke()
            diskHeld
        },
        { now },
        {
            now += LOOK_MS
            check(now < HOUR_MS) { "the process never ends" }
        }
    )

    private fun endsAt(retire: () -> Boolean = { true }): Long = runBlocking {
        life.awaitDone(retire)
        now
    }

    @Test
    fun aProcessNobodyStartsAVmInEnds() = assertEquals(VmHost.NO_START_MS, endsAt())

    @Test
    fun itsLastClientTakesItAlong() {
        happens[3] = { life.unbound() }
        assertEquals(3 * LOOK_MS, endsAt())
    }

    @Test
    fun aClientThatComesBackKeepsItForAStart() {
        happens[1] = {
            life.unbound()
            life.bound()
        }
        assertEquals(VmHost.NO_START_MS, endsAt())
    }

    @Test
    fun aStartKeepsItForTheNextVm() {
        happens[8] = {
            life.unbound()
            life.started()
        }
        assertEquals(8 * LOOK_MS + VmHost.NO_START_MS, endsAt())
    }

    /** One that fails as the last did leaves the state as it was: no change that anyone is sure to be told of. */
    @Test
    fun aVmThatFailsAsTheLastDidKeepsNothing() {
        val failed = VmState.Failed("no disk")
        state.value = failed
        happens[1] = { state.value = VmState.Starting }
        runBlocking {
            launch {
                state.first { it.up() }
                state.value = failed
            }
            life.awaitDone { true }
        }
        assertEquals(2 * LOOK_MS + VmHost.TELL_MS, now)
    }

    @Test
    fun aDiskThatIsStillClaimedKeepsIt() {
        diskHeld = true
        life.unbound()
        happens[20] = { diskHeld = false }
        assertEquals(20 * LOOK_MS, endsAt())
    }

    @Test
    fun aStartThatGotInFirstKeepsIt() {
        life.unbound()
        var asked = 0
        assertEquals(2 * LOOK_MS, endsAt { ++asked == 3 })
    }

    private companion object {
        const val LOOK_MS = 250L
        const val HOUR_MS = 3_600_000L
    }
}
