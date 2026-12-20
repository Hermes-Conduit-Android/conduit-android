package app.conduit.android.launch

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetSpec
import app.conduit.android.data.AgentWidgetStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Background work for agent-built widgets: the periodic binding refresh
 * (JobScheduler, the platform scheduler the app already uses; 15–60 minutes
 * per the spec's `refresh_minutes`) and one-shot button prompts.
 */
class AgentWidgetJobService : JobService() {

    @Volatile private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as? ConduitApp ?: return false
        val extras = params.extras
        val widgetId = extras.getString(AgentWidgetProvider.EXTRA_WIDGET_ID)
        val blockId = extras.getString(AgentWidgetProvider.EXTRA_BLOCK_ID)
        val prompt = extras.getString(EXTRA_PROMPT)
        activeJob?.cancel()
        activeJob = app.appScope.launch {
            try {
                if (prompt != null && widgetId != null && blockId != null) {
                    runPromptAction(app, widgetId, blockId, prompt)
                } else {
                    AgentWidgetRefresh.refresh(this@AgentWidgetJobService, app, widgetId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // A failed refresh keeps the last values; the footer shows the next error.
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        activeJob?.cancel()
        activeJob = null
        return false
    }

    private suspend fun runPromptAction(app: ConduitApp, widgetId: String, blockId: String, prompt: String) {
        val context = this
        val record = AgentWidgetStore.get(context, widgetId) ?: return
        val today = AgentWidgetLogic.today()
        if (!AgentWidgetLogic.canCall(record.state, today)) {
            AgentWidgetStore.updateState(context, widgetId, record.state.copy(values = record.state.values + (blockId to "Daily limit reached")))
            AgentWidgetProvider.refreshRecord(context, widgetId)
            return
        }
        val called = AgentWidgetLogic.recordCall(record.state, today)
        AgentWidgetStore.updateState(context, widgetId, called.copy(values = called.values + (blockId to "…")))
        AgentWidgetProvider.refreshRecord(context, widgetId)
        val reply = AgentWidgetPrompt.run(app, prompt, record.profile, record.spec.title)
        val latest = AgentWidgetStore.get(context, widgetId) ?: return
        val value = reply ?: "No reply"
        AgentWidgetStore.updateState(
            context,
            widgetId,
            latest.state.copy(values = latest.state.values + (blockId to value), updatedAt = System.currentTimeMillis()),
        )
        AgentWidgetProvider.refreshRecord(context, widgetId)
    }

    companion object {
        const val JOB_ID_REFRESH = 42110
        const val JOB_ID_ACTION = 42111
        const val EXTRA_PROMPT = "app.conduit.android.extra.AGENT_WIDGET_PROMPT"

        private fun scheduler(context: Context): JobScheduler? =
            context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler

        /** Schedules the periodic refresh at the shortest interval any placed widget asked for. */
        fun schedulePeriodic(context: Context) {
            val s = scheduler(context) ?: return
            val records = AgentWidgetStore.all(context)
            if (records.isEmpty()) return
            val minutes = (records.minOfOrNull { it.spec.refreshMinutes } ?: AgentWidgetSpec.DEFAULT_REFRESH_MINUTES)
                .coerceIn(AgentWidgetSpec.MIN_REFRESH_MINUTES, AgentWidgetSpec.MAX_REFRESH_MINUTES)
            val info = JobInfo.Builder(JOB_ID_REFRESH, ComponentName(context, AgentWidgetJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setPeriodic(minutes * 60_000L)
                .build()
            s.schedule(info)
        }

        /** Refreshes one widget (or all) as soon as the network allows. */
        fun refreshNow(context: Context, widgetId: String?) {
            val s = scheduler(context) ?: return
            val extras = PersistableBundle().apply {
                widgetId?.let { putString(AgentWidgetProvider.EXTRA_WIDGET_ID, it) }
            }
            val info = JobInfo.Builder(JOB_ID_ACTION, ComponentName(context, AgentWidgetJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setExtras(extras)
                .setOverrideDeadline(1_000L)
                .build()
            s.cancel(JOB_ID_ACTION)
            s.schedule(info)
        }

        /** Runs a button's prompt in the background and puts the reply under the button. */
        fun runPrompt(context: Context, widgetId: String, blockId: String, prompt: String) {
            val s = scheduler(context) ?: return
            val extras = PersistableBundle().apply {
                putString(AgentWidgetProvider.EXTRA_WIDGET_ID, widgetId)
                putString(AgentWidgetProvider.EXTRA_BLOCK_ID, blockId)
                putString(EXTRA_PROMPT, prompt)
            }
            val info = JobInfo.Builder(JOB_ID_ACTION, ComponentName(context, AgentWidgetJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setExtras(extras)
                .setOverrideDeadline(1_000L)
                .build()
            s.cancel(JOB_ID_ACTION)
            s.schedule(info)
        }
    }
}
