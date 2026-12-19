package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.HostState
import dev.nickolaj.pocketnix.host.HostStateSource
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow

/** A phone that's charging on Wi-Fi, for the guest's jobs, whose waits are a test's. */
internal class FakeJobPhone(waits: JobWaits = SHORT) :
    PhoneJobs,
    HostStateSource,
    JobNotices {
    @Volatile override var allowed = true

    /** Each plan the phone was given, in order. */
    val plans = CopyOnWriteArrayList<List<PhoneJob>>()

    override fun schedule(plan: List<PhoneJob>) {
        plans += plan
    }

    override fun scheduled(): Set<Int> = plans.lastOrNull().orEmpty().mapTo(HashSet()) { it.id }

    override val state = MutableStateFlow<HostState?>(HostState("UTC", online = true, metered = false, charging = true, batteryLow = false, powerSave = false))

    fun plug(charging: Boolean) {
        state.value = state.value!!.copy(charging = charging)
    }

    override fun start() = Unit
    override fun stop() = Unit

    /** What the user was told, in order. */
    val told = CopyOnWriteArrayList<Pair<String, JobEnd>>()

    override fun tell(job: String, end: JobEnd) {
        told += job to end
    }

    /** The clock, in ms since the epoch. */
    @Volatile var now = 1_700_000_000_000L

    /** The clock throws, as anything in the runner might. */
    @Volatile var broken = false

    val world = JobWorld(this, this, this, waits) {
        check(!broken) { "no clock" }
        now
    }

    companion object {
        val SHORT = JobWaits(
            conditionsMs = 200,
            settleMs = 2_000,
            serviceMs = 1_000,
            toleranceMs = 300,
            stopMs = 2_000,
            overrunMs = 500,
            resendMs = 50,
            updatesMs = 5_000,
            quietMs = 150,
            powerOffMs = 5_000
        )
    }
}
