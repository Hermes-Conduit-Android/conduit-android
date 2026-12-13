package app.conduit.android.push

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import android.util.Log
import app.conduit.android.ConduitApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Periodic background poller for Direct Connection, built on Android's native
 * [JobScheduler] / [JobService] (API 26+, zero extra Gradle dependencies).
 *
 * Runs roughly every 15 minutes when network connectivity is available, calling
 * [DirectHostPushWatcher.pollOnce] to surface pending approvals, questions,
 * replies, and Pulse cards without needing Firebase or a push relay.
 */
class DirectPushJobService : JobService() {

    @Volatile
    private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as? ConduitApp ?: return false
        if (!app.pushService.shouldRunDirectWatcher()) {
            cancel(this)
            return false
        }
        if (shouldSkipSweep(
                DirectNotificationService.isActive,
                app.directPushWatcher.isRunning,
                app.directPushWatcher.lastFullSweepElapsedMs,
                SystemClock.elapsedRealtime(),
            )
        ) {
            return false
        }
        activeJob?.cancel()
        activeJob = app.appScope.launch {
            try {
                app.directPushWatcher.pollOnce()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "Direct background poll failed: ${t.javaClass.simpleName}")
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        activeJob?.cancel()
        activeJob = null
        return true
    }

    companion object {
        const val JOB_ID = 42107
        const val PERIODIC_INTERVAL_MS = 15L * 60L * 1000L
        const val FLEX_MS = 5L * 60L * 1000L
        /** Skip a redundant JobScheduler sweep when the live FGS swept within this window on elapsedRealtime. */
        const val FRESH_SWEEP_MS = 6L * 60L * 1000L
        private const val TAG = "ConduitDirectPush"

        /** Skip when the live FGS swept recently on elapsedRealtime (Doze-safe). */
        internal fun shouldSkipSweep(
            serviceActive: Boolean,
            watcherRunning: Boolean,
            lastSweepElapsedMs: Long,
            nowElapsedMs: Long,
            freshnessMs: Long = FRESH_SWEEP_MS,
        ): Boolean = serviceActive && watcherRunning && lastSweepElapsedMs > 0L &&
            (nowElapsedMs - lastSweepElapsedMs) in 0L until freshnessMs

        /**
         * Schedules the periodic Direct Connection background poll if not
         * already pending (preserves the existing cadence on repeated app
         * launches so the next run is not pushed further out).
         */
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val component = ComponentName(context, DirectPushJobService::class.java)
            val info = JobInfo.Builder(JOB_ID, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(PERIODIC_INTERVAL_MS, FLEX_MS)
                .setPersisted(true)
                .build()
            scheduler.schedule(info)
        }

        /** Cancels the periodic background poll (e.g., when switching to FCM or turning off notifications). */
        fun cancel(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            scheduler.cancel(JOB_ID)
        }

        /** Whether the periodic background job is currently scheduled with [JobScheduler]. */
        fun isScheduled(context: Context): Boolean {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return false
            return scheduler.getPendingJob(JOB_ID) != null
        }
    }
}
