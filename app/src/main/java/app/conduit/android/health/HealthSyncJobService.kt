package app.conduit.android.health

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import app.conduit.android.ConduitApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Periodic [JobScheduler] sync for Health Connect sharing (API 26+, zero extra deps). */
class HealthSyncJobService : JobService() {

    @Volatile private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as? ConduitApp ?: return false
        if (app.credentialStore.load() == null || !app.healthController.state.value.isOn) { cancel(this); return false }
        if (app.appLock.locked.value) return false
        activeJob?.cancel()
        activeJob = app.appScope.launch {
            try {
                app.healthController.syncInBackground()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "Health background sync failed: ${t.javaClass.simpleName}")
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
        const val JOB_ID = 42109
        const val PERIODIC_INTERVAL_MS = 15L * 60L * 1000L
        const val FLEX_MS = 5L * 60L * 1000L
        /** Lets periodic runs that fire early in the flex window proceed instead of skipping a full cycle. */
        const val BACKGROUND_MIN_GAP_MS = PERIODIC_INTERVAL_MS - FLEX_MS
        private const val TAG = "ConduitHealthSync"

        /** Null [backgroundSupported] preserves an armed job on cold start until the async check finishes. */
        internal fun shouldSchedule(isOn: Boolean, available: Boolean, backgroundSupported: Boolean?, backgroundGranted: Boolean) =
            isOn && available && (backgroundSupported == null || (backgroundSupported && backgroundGranted))

        private fun scheduler(context: Context) = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler

        fun schedule(context: Context) {
            val s = scheduler(context) ?: return
            if (s.getPendingJob(JOB_ID) != null) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(context, HealthSyncJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(PERIODIC_INTERVAL_MS, FLEX_MS)
                .setPersisted(true)
                .build()
            s.schedule(info)
        }

        fun cancel(context: Context) { scheduler(context)?.cancel(JOB_ID) }
    }
}
