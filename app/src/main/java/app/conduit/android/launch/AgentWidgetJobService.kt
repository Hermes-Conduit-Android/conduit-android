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
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetSpec
import app.conduit.android.data.AgentWidgetState
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.tr
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Background work for agent-built widgets: periodic binding refresh
 * (JobScheduler, 15–60 min), "refresh now", button/toggle prompts, quick-input
 * prompts, and bidirectional checklist/counter sync prompts.
 */
class AgentWidgetJobService : JobService() {
    private val running = ConcurrentHashMap<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as? ConduitApp ?: return false
        val ex = params.extras
        val mode = ex.getString(EXTRA_MODE)
        val widgetId = ex.getString(AgentWidgetProvider.EXTRA_WIDGET_ID)
        val blockId = ex.getString(AgentWidgetProvider.EXTRA_BLOCK_ID)
        val actionKey = ex.getString(EXTRA_ACTION_KEY)
        val nonce = ex.getString(AgentWidgetProvider.EXTRA_NONCE)
        val jobId = params.jobId
        running.remove(jobId)?.cancel()
        val job = app.appScope.launch(start = CoroutineStart.LAZY) {
            try {
                when {
                    mode == MODE_SYNC -> if (widgetId != null && blockId != null && nonce != null) {
                        runSyncAction(app, widgetId, nonce, blockId, ex.getString(EXTRA_CHANGE_DESC).orEmpty())
                    }
                    mode == MODE_INPUT -> if (widgetId != null && blockId != null && nonce != null && actionKey != null) {
                        runInputAction(app, widgetId, nonce, blockId, actionKey, ex.getString(EXTRA_USER_INPUT).orEmpty())
                    }
                    actionKey != null && widgetId != null && blockId != null && nonce != null ->
                        runPromptAction(app, widgetId, nonce, blockId, actionKey)
                    else -> AgentWidgetRefresh.refresh(this@AgentWidgetJobService, app, widgetId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Failed refresh keeps last values; footer surfaces the error.
            } finally {
                running.remove(jobId, coroutineContext[Job])
                jobFinished(params, false)
            }
        }
        running[jobId] = job
        job.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        return false
    }

    private suspend fun runPromptAction(app: ConduitApp, widgetId: String, nonce: String, blockId: String, actionKey: String) {
        val record = AgentWidgetStore.get(this, widgetId)?.takeIf { it.nonce == nonce } ?: return
        val promptPair = when (val b = record.spec.findBlock(blockId)) {
            is AgentWidgetBlock.Button -> (b.action as? AgentWidgetAction.Prompt)?.let { it.prompt to it.confirm }
            is AgentWidgetBlock.Toggle -> (if (AgentWidgetLogic.toggleValue(b, record.state)) b.onPrompt else b.offPrompt)?.let { it to b.confirm }
            else -> null
        }
        if (promptPair == null || AgentWidgetLogic.actionKey(promptPair.first, promptPair.second) != actionKey) {
            return updateBlockStatus(widgetId, nonce, blockId, tr("Changed — tap again"))
        }
        executePrompt(app, record, nonce, blockId, AgentWidgetLogic.renderPrompt(promptPair.first, record.spec, record.state))
    }

    private suspend fun runInputAction(app: ConduitApp, widgetId: String, nonce: String, blockId: String, actionKey: String, userInput: String) {
        val record = AgentWidgetStore.get(this, widgetId)?.takeIf { it.nonce == nonce } ?: return
        val promptPair = inputPromptPair(record.spec.findBlock(blockId))
        if (promptPair == null || AgentWidgetLogic.actionKey(promptPair.first, promptPair.second) != actionKey) {
            return updateBlockStatus(widgetId, nonce, blockId, tr("Changed — tap again"))
        }
        executePrompt(app, record, nonce, blockId, AgentWidgetLogic.renderPrompt(promptPair.first, record.spec, record.state, input = userInput))
    }

    private suspend fun executePrompt(app: ConduitApp, record: AgentWidgetRecord, nonce: String, blockId: String, rendered: String) {
        if (!AgentWidgetRefresh.owned(app, record)) return updateBlockStatus(record.id, nonce, blockId, tr("Switch to this widget's dashboard"))
        if (!AgentWidgetStore.reserveCall(this, record.id, nonce)) return updateBlockStatus(record.id, nonce, blockId, tr("Daily limit reached"))
        val startedAt = markInFlight(record.id, nonce, blockId)
        try {
            val expectedRevs = record.state.localRevs
            val res = AgentWidgetPrompt.runSession(
                app, rendered, record.profile, tr("Widget") + ": " + record.spec.title,
                record.dashboardId, record.state.sessionId, record.state.sessionTurns,
            ) { AgentWidgetRefresh.owned(app, record) }
            if (res == null) {
                finishInFlightWithStatus(record, nonce, blockId, startedAt, tr("No reply yet — check the chat"))
            } else if (!AgentWidgetRefresh.owned(app, record)) {
                AgentWidgetStore.updateState(this, record.id, nonce) { clearOwnedInFlight(it, blockId, startedAt) }
                AgentWidgetProvider.refreshRecord(this, record.id)
            } else {
                AgentWidgetStore.update(this, record.id, nonce) { latest ->
                    if (latest.spec != record.spec || latest.dashboardId != record.dashboardId) {
                        return@update latest.copy(state = clearOwnedInFlight(latest.state, blockId, startedAt))
                    }
                    val st = latest.state
                    val ownedFlight = st.running[blockId] == startedAt
                    val structured = AgentWidgetLogic.applyStructuredReply(latest.spec, st, res.reply, expectedRevs)
                    val base = if (structured != null) {
                        if (ownedFlight && structured.values[blockId] == "…") structured.copy(values = structured.values - blockId) else structured
                    } else if (ownedFlight) {
                        st.copy(values = st.values + (blockId to res.reply.take(500)))
                    } else {
                        st
                    }
                    val nextTurns = if (res.reused && st.sessionId == res.sessionId) st.sessionTurns + 1 else if (res.reused) st.sessionTurns else 1
                    latest.copy(
                        state = base.copy(
                            running = if (ownedFlight) base.running - blockId else base.running,
                            sessionId = if (res.reused) (st.sessionId ?: res.sessionId) else res.sessionId,
                            sessionTurns = nextTurns,
                            updatedAt = System.currentTimeMillis(),
                        ),
                    )
                }
                AgentWidgetProvider.refreshRecord(this, record.id)
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                finishInFlightWithStatus(record, nonce, blockId, startedAt, tr("Interrupted — check the chat"))
            }
            throw e
        }
    }

    private suspend fun runSyncAction(app: ConduitApp, widgetId: String, nonce: String, blockId: String, changeDesc: String) {
        val record = AgentWidgetStore.get(this, widgetId)?.takeIf { it.nonce == nonce } ?: return
        val syncPrompt = when (val b = record.spec.findBlock(blockId)) {
            is AgentWidgetBlock.Checklist -> b.syncPrompt
            is AgentWidgetBlock.Counter -> b.onChangePrompt
            else -> null
        } ?: return
        if (!AgentWidgetRefresh.owned(app, record)) {
            return setSyncError(widgetId, nonce, tr("Switch to this widget's dashboard"))
        }
        if (!AgentWidgetStore.reserveCall(this, widgetId, nonce)) {
            return setSyncError(widgetId, nonce, tr("Daily limit reached"))
        }
        val expectedRevs = record.state.localRevs
        try {
            val res = AgentWidgetPrompt.runSession(
                app, AgentWidgetLogic.renderPrompt(syncPrompt, record.spec, record.state, change = changeDesc),
                record.profile, tr("Widget") + ": " + record.spec.title,
                record.dashboardId, record.state.sessionId, record.state.sessionTurns,
            ) { AgentWidgetRefresh.owned(app, record) }
            if (res == null) {
                return setSyncError(widgetId, nonce, tr("Sync didn't finish — tap to refresh"))
            }
            if (!AgentWidgetRefresh.owned(app, record)) return
            AgentWidgetStore.update(this, widgetId, nonce) { latest ->
                if (latest.spec != record.spec || latest.dashboardId != record.dashboardId) return@update latest
                val st = latest.state
                val nextTurns = if (res.reused && st.sessionId == res.sessionId) st.sessionTurns + 1 else if (res.reused) st.sessionTurns else 1
                latest.copy(
                    state = (AgentWidgetLogic.applyStructuredReply(latest.spec, st, res.reply, expectedRevs) ?: st).copy(
                        sessionId = if (res.reused) (st.sessionId ?: res.sessionId) else res.sessionId,
                        sessionTurns = nextTurns,
                        error = null,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
            AgentWidgetProvider.refreshRecord(this, widgetId)
        } catch (e: CancellationException) {
            withContext(NonCancellable) { setSyncError(widgetId, nonce, tr("Sync interrupted — tap to refresh")) }
            throw e
        }
    }

    private fun setSyncError(widgetId: String, nonce: String, message: String) {
        AgentWidgetStore.updateState(this, widgetId, nonce) { it.copy(error = message) }
        AgentWidgetProvider.refreshRecord(this, widgetId)
    }

    private fun markInFlight(widgetId: String, nonce: String, blockId: String): Long {
        var startedAt = 0L
        AgentWidgetStore.updateState(this, widgetId, nonce) { st ->
            startedAt = maxOf(System.currentTimeMillis(), (st.running[blockId] ?: 0L) + 1L)
            st.copy(values = st.values + (blockId to "…"), running = st.running + (blockId to startedAt))
        }
        AgentWidgetProvider.refreshRecord(this, widgetId)
        return startedAt
    }

    private fun finishInFlightWithStatus(record: AgentWidgetRecord, nonce: String, blockId: String, startedAt: Long, text: String) {
        AgentWidgetStore.update(this, record.id, nonce) { latest ->
            if (latest.state.running[blockId] != startedAt) return@update latest
            if (latest.spec != record.spec || latest.dashboardId != record.dashboardId) {
                latest.copy(state = clearOwnedInFlight(latest.state, blockId, startedAt))
            } else {
                latest.copy(state = latest.state.copy(values = latest.state.values + (blockId to text), running = latest.state.running - blockId))
            }
        }
        AgentWidgetProvider.refreshRecord(this, record.id)
    }

    private fun updateBlockStatus(widgetId: String, nonce: String, blockId: String, text: String) {
        AgentWidgetStore.updateState(this, widgetId, nonce) {
            it.copy(values = it.values + (blockId to text), running = it.running - blockId)
        }
        AgentWidgetProvider.refreshRecord(this, widgetId)
    }

    companion object {
        const val JOB_ID_REFRESH = 42110
        const val JOB_ID_REFRESH_NOW = 42111
        private const val JOB_ID_ACTION_FIRST = 42200
        private const val JOB_ID_ACTION_SLOTS = 500
        const val EXTRA_ACTION_KEY = "app.conduit.android.extra.AGENT_WIDGET_ACTION_KEY"
        private const val EXTRA_MODE = "app.conduit.android.extra.AGENT_WIDGET_MODE"
        private const val EXTRA_USER_INPUT = "app.conduit.android.extra.AGENT_WIDGET_USER_INPUT"
        private const val EXTRA_CHANGE_DESC = "app.conduit.android.extra.AGENT_WIDGET_CHANGE_DESC"
        private const val MODE_INPUT = "input"
        private const val MODE_SYNC = "sync"
        private const val PREFS = "conduit_agent_widget_jobs"
        private const val KEY_NEXT_ACTION = "next_action"

        private fun scheduler(context: Context) = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler

        fun schedulePeriodic(context: Context) {
            val s = scheduler(context) ?: return
            val placed = AgentWidgetStore.all(context).filter { it.appWidgetId != null }
            if (placed.isEmpty()) { s.cancel(JOB_ID_REFRESH); return }
            val minutes = (placed.minOfOrNull { it.spec.refreshMinutes } ?: AgentWidgetSpec.DEFAULT_REFRESH_MINUTES)
                .coerceIn(AgentWidgetSpec.MIN_REFRESH_MINUTES, AgentWidgetSpec.MAX_REFRESH_MINUTES)
            s.schedule(
                JobInfo.Builder(JOB_ID_REFRESH, ComponentName(context, AgentWidgetJobService::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .setPeriodic(minutes * 60_000L)
                    .build(),
            )
        }

        fun refreshNow(context: Context, widgetId: String?) {
            scheduleOneShot(context, JOB_ID_REFRESH_NOW, 1_000L) {
                widgetId?.let { putString(AgentWidgetProvider.EXTRA_WIDGET_ID, it) }
            }
        }

        fun runPrompt(context: Context, record: AgentWidgetRecord, blockId: String, action: AgentWidgetAction.Prompt) =
            runPromptKeyed(context, record, blockId, AgentWidgetLogic.actionKey(action))

        fun runPromptKeyed(context: Context, record: AgentWidgetRecord, blockId: String, actionKey: String) {
            scheduleOneShot(context, nextActionJobId(context), 1_000L) {
                putString(AgentWidgetProvider.EXTRA_WIDGET_ID, record.id)
                putString(AgentWidgetProvider.EXTRA_NONCE, record.nonce)
                putString(AgentWidgetProvider.EXTRA_BLOCK_ID, blockId)
                putString(EXTRA_ACTION_KEY, actionKey)
            }
        }

        internal fun inputPromptPair(block: AgentWidgetBlock?): Pair<String, String?>? = when (block) {
            is AgentWidgetBlock.Input -> block.prompt?.takeIf { it.isNotBlank() }?.let { it to null }
            is AgentWidgetBlock.Button -> (block.action as? AgentWidgetAction.InputPrompt)?.let { it.prompt to it.confirm }
            else -> null
        }

        internal fun clearOwnedInFlight(state: AgentWidgetState, blockId: String, startedAt: Long): AgentWidgetState {
            if (state.running[blockId] != startedAt) return state
            return state.copy(
                values = if (state.values[blockId] == "…") state.values - blockId else state.values,
                running = state.running - blockId,
            )
        }

        fun runInputPrompt(context: Context, record: AgentWidgetRecord, blockId: String, actionKey: String, userInput: String) {
            scheduleOneShot(context, nextActionJobId(context), 1_000L) {
                putString(EXTRA_MODE, MODE_INPUT)
                putString(AgentWidgetProvider.EXTRA_WIDGET_ID, record.id)
                putString(AgentWidgetProvider.EXTRA_NONCE, record.nonce)
                putString(AgentWidgetProvider.EXTRA_BLOCK_ID, blockId)
                putString(EXTRA_ACTION_KEY, actionKey)
                putString(EXTRA_USER_INPUT, userInput.take(500))
            }
        }

        fun runStateSync(context: Context, record: AgentWidgetRecord, blockId: String, changeDesc: String) {
            scheduleOneShot(context, nextActionJobId(context), 2_000L) {
                putString(EXTRA_MODE, MODE_SYNC)
                putString(AgentWidgetProvider.EXTRA_WIDGET_ID, record.id)
                putString(AgentWidgetProvider.EXTRA_NONCE, record.nonce)
                putString(AgentWidgetProvider.EXTRA_BLOCK_ID, blockId)
                putString(EXTRA_CHANGE_DESC, changeDesc.take(300))
            }
        }

        private fun scheduleOneShot(context: Context, jobId: Int, deadlineMs: Long, fill: PersistableBundle.() -> Unit) {
            val s = scheduler(context) ?: return
            val extras = PersistableBundle().apply(fill)
            s.schedule(
                JobInfo.Builder(jobId, ComponentName(context, AgentWidgetJobService::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setExtras(extras)
                    .setOverrideDeadline(deadlineMs)
                    .build(),
            )
        }

        @Synchronized
        private fun nextActionJobId(context: Context): Int {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val busy = scheduler(context)?.allPendingJobs.orEmpty().map { it.id }.toSet()
            var slot = prefs.getInt(KEY_NEXT_ACTION, 0)
            repeat(JOB_ID_ACTION_SLOTS) {
                val id = JOB_ID_ACTION_FIRST + slot
                slot = (slot + 1) % JOB_ID_ACTION_SLOTS
                if (id !in busy) { prefs.edit().putInt(KEY_NEXT_ACTION, slot).apply(); return id }
            }
            prefs.edit().putInt(KEY_NEXT_ACTION, slot).apply()
            return JOB_ID_ACTION_FIRST + slot
        }
    }
}
