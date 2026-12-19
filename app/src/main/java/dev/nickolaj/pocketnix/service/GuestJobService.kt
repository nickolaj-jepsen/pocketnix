package dev.nickolaj.pocketnix.service

import android.app.job.JobParameters
import android.app.job.JobService
import dev.nickolaj.pocketnix.PocketnixApp
import dev.nickolaj.pocketnix.core.guard

/**
 * Android starts this when a job of the guest's may be due ([dev.nickolaj.pocketnix.PhoneJobs]). It lasts until [VmService]
 * keeps the app, as an Android job ends after some minutes and a guest's may take hours.
 */
class GuestJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean = guard("a guest's job", false) {
        (application as PocketnixApp).vm.jobs.fire(params.jobId) { jobFinished(params, false) }
        true
    }

    // What was begun goes on by itself, and plans the next one.
    override fun onStopJob(params: JobParameters): Boolean = false
}
