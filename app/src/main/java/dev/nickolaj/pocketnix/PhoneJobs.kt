package dev.nickolaj.pocketnix

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PowerManager
import android.util.Log

/** The phone's scheduler, as the guest's jobs need it. */
interface PhoneJobs {
    /** The app may start the VM from the background: Android doesn't restrict its battery use. Asked each time, as nothing tells of a change. */
    val allowed: Boolean

    /** Has the phone wake the app for [plan] and nothing else. It ends any of these Android jobs that is running, even one in [plan]. */
    fun schedule(plan: List<PhoneJob>)

    /** The ids of those scheduled, running ones included. */
    fun scheduled(): Set<Int>
}

/** [PhoneJobs] by Android's `JobScheduler`, which starts [service]. They outlast a reboot of the phone, not a force-stop of the app. */
class AndroidPhoneJobs(private val context: Context, private val service: Class<out JobService>) : PhoneJobs {
    private val scheduler: JobScheduler? = context.getSystemService(JobScheduler::class.java)?.forNamespace(NAMESPACE)

    override val allowed: Boolean
        get() = context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true

    override fun schedule(plan: List<PhoneJob>) {
        val scheduler = scheduler ?: return
        for (gone in scheduled() - plan.map { it.id }.toSet()) scheduler.cancel(gone)
        for (job in plan) {
            // One that Android won't take mustn't keep the rest from it.
            runCatching { check(scheduler.schedule(info(job)) == JobScheduler.RESULT_SUCCESS) { "refused" } }
                .onFailure { Log.w(TAG, "can't schedule $job: ${it.message}") }
        }
    }

    private fun info(job: PhoneJob): JobInfo = JobInfo.Builder(job.id, ComponentName(context, service))
        .setPersisted(true)
        .setMinimumLatency(job.delayMs)
        .setRequiresCharging(job.charging)
        .setRequiredNetworkType(if (job.unmetered) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_NONE)
        .build()

    override fun scheduled(): Set<Int> = scheduler?.allPendingJobs.orEmpty().mapTo(HashSet()) { it.id }

    private companion object {
        const val TAG = "PhoneJobs"
        const val NAMESPACE = "guest-jobs"
    }
}
