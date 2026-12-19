package app.conduit.android.push

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import app.conduit.android.ConduitApp
import app.conduit.android.data.DrainResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** One-shot [JobScheduler] drainer for persisted encrypted outbox messages (API 26+, zero extra deps). */
class OutboxDrainJobService : JobService() {

    @Volatile private var activeJob: Job? = null
    @Volatile private var stopped = false

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as? ConduitApp ?: return false
        if (!app.hasPendingOutboxForActiveDashboard(includeOpen = true, includeSending = true)) { cancel(this); return false }
        if (app.appLock.locked.value) return false
        stopped = false
        activeJob?.cancel()
        activeJob = app.appScope.launch {
            var reschedule = false
            try {
                reschedule = shouldReschedule(app.outboxDrainController.drainOnce())
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "Outbox drain failed: ${t.javaClass.simpleName}")
                reschedule = shouldReschedule(
                    app.hasPendingOutboxForActiveDashboard(includeOpen = true, includeSending = true),
                    app.appLock.locked.value,
                )
            } finally {
                if (!stopped) {
                    jobFinished(params, reschedule)
                    if (!reschedule && app.hasPendingOutboxForActiveDashboard(includeOpen = false) && !app.appLock.locked.value) {
                        schedule(this@OutboxDrainJobService)
                    }
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stopped = true
        activeJob?.cancel()
        activeJob = null
        val app = application as? ConduitApp ?: return false
        return shouldReschedule(
            app.hasPendingOutboxForActiveDashboard(includeOpen = true, includeSending = true),
            app.appLock.locked.value,
        )
    }

    companion object {
        const val JOB_ID = 42108
        const val BACKOFF_MS = 15_000L
        private const val TAG = "ConduitOutbox"

        internal fun shouldReschedule(result: DrainResult): Boolean = result == DrainResult.Retry
        internal fun shouldReschedule(hasPendingForActiveDashboard: Boolean, isLocked: Boolean): Boolean =
            hasPendingForActiveDashboard && !isLocked

        private fun scheduler(context: Context): JobScheduler? =
            context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler

        fun schedule(context: Context) {
            val s = scheduler(context) ?: return
            if (s.getPendingJob(JOB_ID) != null) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(context, OutboxDrainJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setBackoffCriteria(BACKOFF_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            s.schedule(info)
        }

        fun cancel(context: Context) { scheduler(context)?.cancel(JOB_ID) }
    }
}
