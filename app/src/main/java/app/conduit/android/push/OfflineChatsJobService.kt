package app.conduit.android.push

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import app.conduit.android.ConduitApp
import app.conduit.android.data.OfflineChatKeeper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Keeps the offline chats fresh a few times a day, on the network the user allows, while the battery isn't low. */
class OfflineChatsJobService : JobService() {
    @Volatile private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as? ConduitApp ?: return false
        activeJob = app.appScope.launch(Dispatchers.IO) {
            // Locked, the choice can't be told yet: the job stays for a later run.
            if (!app.appLock.locked.value && app.offlineChatKeeper.isOn() == false) {
                cancel(this@OfflineChatsJobService)
                jobFinished(params, false)
                return@launch
            }
            val outcome = app.offlineChatKeeper.run()
            // Stopped, the job is Android's to finish.
            jobFinished(params, outcome == OfflineChatKeeper.Outcome.TRY_LATER)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        activeJob?.cancel()
        activeJob = null
        return true
    }

    companion object {
        const val JOB_ID = 42120
        private const val PERIOD_MS = 6 * 60 * 60 * 1000L

        private fun scheduler(context: Context) = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler

        fun schedule(context: Context, wifiOnly: Boolean) {
            val scheduler = scheduler(context) ?: return
            val network = if (wifiOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY
            @Suppress("DEPRECATION") // the request it was built from needs API 28
            if (scheduler.getPendingJob(JOB_ID)?.networkType == network) return
            scheduler.schedule(
                JobInfo.Builder(JOB_ID, ComponentName(context, OfflineChatsJobService::class.java))
                    .setRequiredNetworkType(network)
                    .setRequiresBatteryNotLow(true)
                    .setPeriodic(PERIOD_MS)
                    .setPersisted(true)
                    .build(),
            )
        }

        fun cancel(context: Context) { scheduler(context)?.cancel(JOB_ID) }
    }
}
