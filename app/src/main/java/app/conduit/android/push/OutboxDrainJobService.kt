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

/**
 * One-shot background drainer for persisted outbox messages, built on Android's
 * native [JobScheduler] / [JobService] (API 26+, zero extra Gradle dependencies).
 */
class OutboxDrainJobService : JobService() {

    @Volatile
    private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as? ConduitApp ?: return false
        if (!app.hasPendingOutboxForActiveDashboard()) {
            cancel(this)
            return false
        }
        if (app.appLock.locked.value) {
            return false
        }
        activeJob?.cancel()
        activeJob = app.appScope.launch {
            var reschedule = false
            try {
                val result = app.outboxDrainController.drainOnce()
                reschedule = shouldReschedule(result)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "Outbox drain failed: ${t.javaClass.simpleName}")
                reschedule = shouldReschedule(
                    hasPendingForActiveDashboard = app.hasPendingOutboxForActiveDashboard(),
                    isLocked = app.appLock.locked.value,
                )
            } finally {
                jobFinished(params, reschedule)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        activeJob?.cancel()
        activeJob = null
        val app = application as? ConduitApp ?: return false
        return shouldReschedule(
            hasPendingForActiveDashboard = app.hasPendingOutboxForActiveDashboard(),
            isLocked = app.appLock.locked.value,
        )
    }

    companion object {
        const val JOB_ID = 42108
        const val BACKOFF_MS = 15_000L
        private const val TAG = "ConduitOutbox"

        internal fun shouldReschedule(result: DrainResult): Boolean = result == DrainResult.Retry

        internal fun shouldReschedule(hasPendingForActiveDashboard: Boolean, isLocked: Boolean): Boolean =
            hasPendingForActiveDashboard && !isLocked

        /** Schedules the persisted outbox drain job whenever network connectivity is available. */
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val component = ComponentName(context, OutboxDrainJobService::class.java)
            val info = JobInfo.Builder(JOB_ID, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setBackoffCriteria(BACKOFF_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            scheduler.schedule(info)
        }

        /** Cancels the pending outbox drain job (no pending entries left, or Sign Out). */
        fun cancel(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            scheduler.cancel(JOB_ID)
        }

        /** Whether the outbox drain job is currently scheduled with [JobScheduler]. */
        fun isScheduled(context: Context): Boolean {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return false
            return scheduler.getPendingJob(JOB_ID) != null
        }
    }
}
