package org.example.suiji

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper

class LedgerSyncJob : JobService() {
    private val main = Handler(Looper.getMainLooper())
    private val active = mutableSetOf<JobParameters>()

    override fun onStartJob(params: JobParameters): Boolean {
        active.add(params)
        LedgerRepository.get(applicationContext).runScheduled { retry ->
            main.post { if (active.remove(params)) jobFinished(params, retry) }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        active.remove(params)
        return true
    }

    companion object {
        private const val ON_DEMAND = 7_801
        private const val PERIODIC = 7_802

        internal fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            for (id in listOf(ON_DEMAND, PERIODIC)) {
                if (scheduler.getPendingJob(id) != null) continue
                val job = JobInfo.Builder(id, ComponentName(context, LedgerSyncJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)
                if (id == PERIODIC) job.setPeriodic(15 * 60 * 1000L)
                scheduler.schedule(job.build())
            }
        }

        internal fun cancel(context: Context) {
            context.getSystemService(JobScheduler::class.java)?.let {
                it.cancel(ON_DEMAND)
                it.cancel(PERIODIC)
            }
        }
    }
}
