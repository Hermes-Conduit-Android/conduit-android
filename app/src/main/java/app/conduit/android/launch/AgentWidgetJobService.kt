package app.conduit.android.launch

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetAction
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetSpec
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.tr
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Background work for agent-built widgets: the periodic binding refresh
 * (JobScheduler, the platform scheduler the app already uses; 15–60 minutes
 * per the spec's `refresh_minutes`), "refresh now", and button prompts.
 *
 * Every button tap gets its own job id, so a refresh (or another tap) never
 * replaces or cancels an action that may already have reached the agent.
 */
class AgentWidgetJobService : JobService() {

    private val running = ConcurrentHashMap<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as? ConduitApp ?: return false
        val extras = params.extras
        val widgetId = extras.getString(AgentWidgetProvider.EXTRA_WIDGET_ID)
        val blockId = extras.getString(AgentWidgetProvider.EXTRA_BLOCK_ID)
        val actionKey = extras.getString(EXTRA_ACTION_KEY)
        val jobId = params.jobId
        running.remove(jobId)?.cancel()
        running[jobId] = app.appScope.launch {
            try {
                if (actionKey != null && widgetId != null && blockId != null) {
                    runPromptAction(app, widgetId, blockId, actionKey)
                } else {
                    AgentWidgetRefresh.refresh(this@AgentWidgetJobService, app, widgetId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // A failed refresh keeps the last values; the footer shows the next error.
            } finally {
                running.remove(jobId)
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        return false
    }

    /**
     * Runs one button's prompt. The job carries only which action the user
     * confirmed (its [AgentWidgetLogic.actionKey]); the prompt is re-read
     * here and must still match, and the widget must still belong to the
     * signed-in dashboard.
     */
    private suspend fun runPromptAction(app: ConduitApp, widgetId: String, blockId: String, actionKey: String) {
        val context = this
        val record = AgentWidgetStore.get(context, widgetId) ?: return
        val action = (record.spec.blocks.firstOrNull { it.id == blockId } as? AgentWidgetBlock.Button)?.action
            as? AgentWidgetAction.Prompt
        fun show(text: String) {
            AgentWidgetStore.updateState(context, widgetId) { it.copy(values = it.values + (blockId to text)) }
            AgentWidgetProvider.refreshRecord(context, widgetId)
        }
        if (action == null || AgentWidgetLogic.actionKey(action) != actionKey) return show(tr("Changed — tap again"))
        if (!AgentWidgetRefresh.owned(app, record)) return show(tr("Switch to this widget's dashboard"))
        if (!AgentWidgetStore.reserveCall(context, widgetId)) return show(tr("Daily limit reached"))
        show("…")
        try {
            val reply = AgentWidgetPrompt.run(app, action.prompt, record.profile, record.spec.title)
            show(reply ?: tr("No reply yet — check the chat"))
        } catch (e: CancellationException) {
            // The prompt may already have reached the agent, so it is not
            // retried; the widget says so instead of spinning forever.
            withContext(NonCancellable) { show(tr("Interrupted — check the chat")) }
            throw e
        }
    }

    companion object {
        const val JOB_ID_REFRESH = 42110
        const val JOB_ID_REFRESH_NOW = 42111
        private const val JOB_ID_ACTION_FIRST = 42200
        private const val JOB_ID_ACTION_SLOTS = 500
        const val EXTRA_ACTION_KEY = "app.conduit.android.extra.AGENT_WIDGET_ACTION_KEY"
        private const val PREFS = "conduit_agent_widget_jobs"
        private const val KEY_NEXT_ACTION = "next_action"

        private fun scheduler(context: Context): JobScheduler? =
            context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler

        /**
         * Schedules the periodic sweep at the shortest interval any placed
         * widget asked for, or cancels it when nothing is placed.
         */
        fun schedulePeriodic(context: Context) {
            val s = scheduler(context) ?: return
            val placed = AgentWidgetStore.all(context).filter { it.appWidgetId != null }
            if (placed.isEmpty()) {
                s.cancel(JOB_ID_REFRESH)
                return
            }
            val minutes = (placed.minOfOrNull { it.spec.refreshMinutes } ?: AgentWidgetSpec.DEFAULT_REFRESH_MINUTES)
                .coerceIn(AgentWidgetSpec.MIN_REFRESH_MINUTES, AgentWidgetSpec.MAX_REFRESH_MINUTES)
            val info = JobInfo.Builder(JOB_ID_REFRESH, ComponentName(context, AgentWidgetJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setPeriodic(minutes * 60_000L)
                .build()
            s.schedule(info)
        }

        /** Refreshes one widget (or all) as soon as the network allows; repeated taps coalesce. */
        fun refreshNow(context: Context, widgetId: String?) {
            val s = scheduler(context) ?: return
            val extras = PersistableBundle().apply {
                widgetId?.let { putString(AgentWidgetProvider.EXTRA_WIDGET_ID, it) }
            }
            val info = JobInfo.Builder(JOB_ID_REFRESH_NOW, ComponentName(context, AgentWidgetJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setExtras(extras)
                .setOverrideDeadline(1_000L)
                .build()
            s.schedule(info)
        }

        /** Runs a confirmed button's prompt in its own job and puts the reply under the button. */
        fun runPrompt(context: Context, widgetId: String, blockId: String, action: AgentWidgetAction.Prompt) {
            val s = scheduler(context) ?: return
            val extras = PersistableBundle().apply {
                putString(AgentWidgetProvider.EXTRA_WIDGET_ID, widgetId)
                putString(AgentWidgetProvider.EXTRA_BLOCK_ID, blockId)
                putString(EXTRA_ACTION_KEY, AgentWidgetLogic.actionKey(action))
            }
            val info = JobInfo.Builder(nextActionJobId(context), ComponentName(context, AgentWidgetJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setExtras(extras)
                .setOverrideDeadline(1_000L)
                .build()
            s.schedule(info)
        }

        /** A fresh id from a ring of slots, skipping any still pending or running. */
        @Synchronized
        private fun nextActionJobId(context: Context): Int {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val busy = scheduler(context)?.allPendingJobs.orEmpty().map { it.id }.toSet()
            var slot = prefs.getInt(KEY_NEXT_ACTION, 0)
            repeat(JOB_ID_ACTION_SLOTS) {
                val id = JOB_ID_ACTION_FIRST + slot
                slot = (slot + 1) % JOB_ID_ACTION_SLOTS
                if (id !in busy) {
                    prefs.edit().putInt(KEY_NEXT_ACTION, slot).apply()
                    return id
                }
            }
            prefs.edit().putInt(KEY_NEXT_ACTION, slot).apply()
            return JOB_ID_ACTION_FIRST + slot
        }
    }
}
