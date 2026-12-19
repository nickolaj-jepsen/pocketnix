package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.GuestJob
import dev.nickolaj.pocketnix.agent.HostState
import org.json.JSONObject

/** How a job last went, as the phone keeps it. */
data class JobRecord(
    /** When it last ran, or a run of it came to nothing, in ms since the epoch. */
    val last: Long,
    /** How many times in a row it was cut short or couldn't start since its last run; 0 after a run, however that ended. */
    val tries: Int = 0,
    /** The run under way; one found by a new process is what the last one left. */
    val run: Run? = null
) {
    data class Run(
        /** The run's name in the agent's requests and states. */
        val ref: String,
        /** The engine's `guestReboots` when the run was first asked for, or [UNASKED]: a guest that rebooted since has lost it. */
        val reboots: Int,
        /** The VM is to go off after it. */
        val powerOff: Boolean,
        /** How it went is told already, and only that's left to do. */
        val ended: Boolean = false
    ) {
        companion object {
            /** The agent hasn't heard of the run. */
            const val UNASKED = -1
        }
    }

    companion object {
        /** By the jobs' names. */
        fun json(records: Map<String, JobRecord>): JSONObject = JSONObject().apply {
            for ((name, r) in records) {
                val o = JSONObject().put("last", r.last).put("tries", r.tries)
                r.run?.let { o.put("run", JSONObject().put("ref", it.ref).put("reboots", it.reboots).put("powerOff", it.powerOff).put("ended", it.ended)) }
                put(name, o)
            }
        }

        /** [json]'s records back, without any that can't be read. */
        fun parseAll(text: String?): Map<String, JobRecord> {
            val all = runCatching { JSONObject(text.orEmpty()) }.getOrNull() ?: return emptyMap()
            return all.keys().asSequence().mapNotNull { name -> runCatching { name to parse(all.getJSONObject(name)) }.getOrNull() }.toMap()
        }

        private fun parse(o: JSONObject) = JobRecord(
            last = o.getLong("last"),
            tries = o.getInt("tries"),
            run = o.optJSONObject("run")?.let { Run(it.getString("ref"), it.getInt("reboots"), it.getBoolean("powerOff"), it.optBoolean("ended")) }
        )
    }
}

/** One Android job: the phone wakes the app no sooner than in [delayMs], once the conditions hold. */
data class PhoneJob(
    /** The conditions' own: the same for the same ones, so a new plan replaces the old one's. */
    val id: Int,
    val charging: Boolean,
    val unmetered: Boolean,
    val delayMs: Long
)

/** [PhoneJob.id] of the Android job that wakes the app for this one. */
val GuestJob.phoneJob: Int get() = (if (charging) 1 else 0) + (if (unmetered) 2 else 0)

/** The first wait after a run that came to nothing; each one after that waits twice as long, up to the job's interval. */
internal const val RETRY_MS = 15 * 60 * 1000L
private const val MAX_RETRY_DOUBLINGS = 5

/** When [job] may next run, by [record] and the clock's [now], all in ms since the epoch; [now] or earlier is due. */
fun dueAt(job: GuestJob, record: JobRecord?, now: Long): Long {
    if (record == null) return now
    val wait = if (record.tries <= 0) job.intervalMs else minOf(job.intervalMs, RETRY_MS shl minOf(record.tries - 1, MAX_RETRY_DOUBLINGS))
    return minOf(record.last, now) + wait
}

/**
 * These records with none later than [now], as a clock that was set back leaves them. To be stored before they're gone by:
 * [dueAt] counts a later one as now at each call, so its job would stay an interval away until the clock got there.
 */
fun Map<String, JobRecord>.settled(now: Long): Map<String, JobRecord> = mapValues { (_, r) -> if (r.last > now) r.copy(last = now) else r }

/** The Android jobs that wake the app for [jobs], one for each set of conditions among them, at the first one due. */
fun plan(jobs: List<GuestJob>, records: Map<String, JobRecord>, now: Long): List<PhoneJob> = jobs
    .groupBy { it.charging to it.unmetered }
    .map { (conditions, alike) ->
        val (charging, unmetered) = conditions
        PhoneJob(
            id = alike.first().phoneJob,
            charging = charging,
            unmetered = unmetered,
            delayMs = alike.minOf { dueAt(it, records[it.name], now) - now }.coerceAtLeast(0)
        )
    }
    .sortedBy { it.id }

/** Whether what this job asks of the phone holds. */
fun GuestJob.holds(host: HostState): Boolean = (!charging || host.charging) && (!unmetered || (host.online && !host.metered))
