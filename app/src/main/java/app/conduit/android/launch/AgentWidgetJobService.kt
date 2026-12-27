package app.conduit.android.launch

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.os.PersistableBundle
import app.conduit.android.ConduitApp
import app.conduit.android.data.AgentWidgetAction
import app.conduit.android.data.AgentWidgetBinding
import app.conduit.android.data.AgentWidgetBlock
import app.conduit.android.data.AgentWidgetLogic
import app.conduit.android.data.AgentWidgetParse
import app.conduit.android.data.AgentWidgetRecord
import app.conduit.android.data.AgentWidgetSpec
import app.conduit.android.data.AgentWidgetState
import app.conduit.android.data.AgentWidgetStore
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.DashboardHttpException
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive

/**
 * Background work for agent-built widgets: the periodic binding refresh
 * (JobScheduler, the platform scheduler the app already uses; 15 minutes to a
 * day per the spec's `refresh_minutes`), "refresh now", button prompts and page saves.
 *
 * Every button tap gets its own job id, so a refresh (or another tap) never
 * replaces or cancels an action that may already have reached the agent.
 */
class AgentWidgetJobService : JobService() {

    private val running = ConcurrentHashMap<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        if (params.jobId == JOB_REDRAW) {
            AgentWidgetProvider.refreshAll(this)
            android.os.Handler(mainLooper).post { scheduleRedraw(this) }
            return false
        }
        val app = application as? ConduitApp ?: return false
        val extras = params.extras
        val widgetId = extras.getString(AgentWidgetProvider.EXTRA_WIDGET_ID)
        val blockId = extras.getString(AgentWidgetProvider.EXTRA_BLOCK_ID)
        val actionKey = extras.getString(EXTRA_ACTION_KEY)
        val nonce = extras.getString(AgentWidgetProvider.EXTRA_NONCE)
        val jobId = params.jobId
        running.remove(jobId)?.cancel()
        // Registered before it starts, so its own finally can't miss the entry
        // and a replacement with the same id can't be removed by an old run.
        val job = app.appScope.launch(start = CoroutineStart.LAZY) {
            try {
                if (extras.containsKey(PAGE_KEY)) {
                    savePage(this@AgentWidgetJobService, app, extras)
                } else if (actionKey != null && widgetId != null && blockId != null && nonce != null) {
                    runPromptAction(app, widgetId, nonce, blockId, actionKey, extras)
                } else {
                    val online = getSystemService(ConnectivityManager::class.java)?.activeNetwork != null
                    if (!online && (jobId == JOB_ID_REFRESH || extras.getBoolean(PAGE_ONLY))) catchUpWhenOnline(this@AgentWidgetJobService)
                    AgentWidgetRefresh.refresh(this@AgentWidgetJobService, app, widgetId, extras.getBoolean("manual"), online,
                        nonce = nonce, keepError = extras.getString(KEEP_ERROR), pageOnly = extras.getBoolean(PAGE_ONLY))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // A failed refresh keeps the last values; the footer shows the next error.
            } finally {
                // Only our own entry: a replacement with the same id may already be registered.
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
        // Reading the page again after a save is safe to repeat; a button's action is not.
        return params.extras.getBoolean(PAGE_ONLY)
    }

    /**
     * Runs one button's prompt. The job carries only which action the user
     * confirmed (its [AgentWidgetLogic.actionKey]); the prompt is re-read
     * here and must still match, and the widget must still belong to the
     * signed-in dashboard.
     */
    private suspend fun runPromptAction(
        app: ConduitApp, widgetId: String, nonce: String, blockId: String, actionKey: String, extras: PersistableBundle,
    ) {
        val context = this
        // The nonce pins this to the exact record that was tapped; a deleted
        // widget's job never writes into a newer one with the same id.
        val record = AgentWidgetStore.get(context, widgetId)?.takeIf { it.nonce == nonce && it.owns(extras) } ?: return
        val action = AgentWidgetLogic.button(record, blockId)?.action
            as? AgentWidgetAction.Prompt
        fun show(text: String, inFlight: Boolean = false) {
            AgentWidgetStore.updateState(context, widgetId, nonce) {
                it.copy(
                    values = it.values + (blockId to text),
                    running = if (inFlight) it.running + (blockId to System.currentTimeMillis()) else it.running - blockId,
                )
            }
            AgentWidgetProvider.refreshRecord(context, widgetId)
        }
        if (action == null || AgentWidgetLogic.actionKey(action) != actionKey) return show(tr("Changed — tap again"))
        if (!AgentWidgetRefresh.owned(app, record)) return show(tr("Switch to this widget's dashboard"))
        if (!AgentWidgetStore.reserveCall(context, widgetId, nonce)) return show(tr("Daily limit reached"))
        // Marked as running with a start time: if the process dies mid-wait,
        // the widget later says it didn't finish instead of spinning forever.
        show("…", inFlight = true)
        try {
            val reply = AgentWidgetPrompt.runFull(app, action.prompt, record.profile, record.chatTitle, record.dashboardId) {
                AgentWidgetRefresh.owned(app, record) && AgentWidgetStore.get(context, widgetId)?.nonce == nonce
            }
            show(reply?.take(AgentWidgetParse.MAX_VALUE)?.trimEnd() ?: tr("No reply yet — check the chat"))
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
        internal const val JOB_REDRAW = 42112
        internal const val JOB_ONLINE = 42113
        private const val JOB_ID_ACTION_FIRST = 42200
        private const val JOB_ID_ACTION_SLOTS = 500
        private const val REFRESHING_MIN_MS = 800L
        private const val REFRESHING_MAX_MS = 30_000L
        private const val MAX_SWEEP_MINUTES = 60
        const val EXTRA_ACTION_KEY = "app.conduit.android.extra.AGENT_WIDGET_ACTION_KEY"
        private const val PLACEMENT = "placement"
        private fun AgentWidgetRecord.owns(extras: PersistableBundle) =
            !extras.containsKey(PLACEMENT) || extras.getInt(PLACEMENT) in placements

        private fun AgentWidgetRecord.sharesPages(other: AgentWidgetRecord) =
            dashboardId.equals(other.dashboardId, ignoreCase = true) && profile == other.profile

        private fun AgentWidgetRecord.savesTo(other: AgentWidgetRecord, page: String) =
            sharesPages(other) && spec.blocks.any { block ->
                val buttons = if (block is AgentWidgetBlock.Repeat) block.buttons else listOfNotNull(block as? AgentWidgetBlock.Button)
                buttons.any { (it.action as? AgentWidgetAction.Page)?.page == page }
            }

        private const val PAGE_KEY = "page_key"
        private const val KEEP_ERROR = "keep_error"
        private const val PAGE_ONLY = "page_only"
        private const val UNDO = "undo"
        // Keep a write and its Undo in order, without blocking unrelated keys on one slow request.
        private val writes = Array(64) { Mutex() }
        private const val STARTED = "started"
        private const val PREFS = "conduit_agent_widget_jobs"
        private const val KEY_NEXT_ACTION = "next_action"

        internal fun catchUpWhenOnline(context: Context) {
            val jobs = scheduler(context) ?: return
            if (jobs.getPendingJob(JOB_ONLINE) != null) return
            if (AgentWidgetStore.all(context).none { it.placements.isNotEmpty() && (it.spec.hasBinding || it.spec.pictures.isNotEmpty()) }) return
            jobs.schedule(JobInfo.Builder(JOB_ONLINE, ComponentName(context, AgentWidgetJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).build())
        }

        private fun scheduler(context: Context): JobScheduler? =
            context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler

        /**
         * Schedules the periodic sweep at the shortest interval any placed
         * widget asked for (an hour at most: each widget's own interval decides
         * whether it is due), or cancels it when nothing is placed.
         */
        fun schedulePeriodic(context: Context) {
            scheduleRedraw(context)
            val s = scheduler(context) ?: return
            val placed = AgentWidgetStore.all(context).filter { it.placements.isNotEmpty() }
            if (placed.isEmpty()) {
                s.cancel(JOB_ONLINE)
                s.cancel(JOB_ID_REFRESH)
                return
            }
            val minutes = (placed.minOfOrNull { it.spec.refreshMinutes } ?: AgentWidgetSpec.DEFAULT_REFRESH_MINUTES)
                .coerceIn(AgentWidgetSpec.MIN_REFRESH_MINUTES, MAX_SWEEP_MINUTES)
            val info = JobInfo.Builder(JOB_ID_REFRESH, ComponentName(context, AgentWidgetJobService::class.java))
                .setRequiredNetworkType(if (placed.any { it.spec.health.isNotEmpty() }) JobInfo.NETWORK_TYPE_NONE else JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setPeriodic(minutes * 60_000L)
                .build()
            s.schedule(info)
        }

        /** One offline wake-up for the next display change across all placements. */
        @Synchronized
        fun scheduleRedraw(context: Context, reset: Boolean = false) {
            val scheduler = scheduler(context) ?: return
            if (reset) scheduler.cancel(JOB_REDRAW)
            val now = System.currentTimeMillis()
            val zone = ZoneId.systemDefault()
            val midnight = LocalDate.now(zone).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val next = AgentWidgetStore.all(context).filter { it.placements.isNotEmpty() }.minOfOrNull {
                val age = if (it.spec.maxAge != null || it.spec.hasBinding) it.expires(now) else null
                val pending = (it.state.saving.values + it.state.undoing.values).map { start ->
                    start + AgentWidgetLogic.ACTION_STALE_MS + 1
                }
                val daily = it.spec.health.isNotEmpty() || it.spec.blocks.any { block -> block is AgentWidgetBlock.Countdown }
                val rollover = if (daily) midnight else null
                val undo = it.state.offers.values.map { start -> start + AgentWidgetLogic.UNDO_MS }
                (pending + undo + it.state.hidden.values + listOfNotNull(age, it.state.savedUntil, rollover))
                    .filter { time -> time > now }.minOrNull() ?: Long.MAX_VALUE
            }.let { listOfNotNull(it, AgentWidgetStore.nextConfirmExpiry(context, now)).minOrNull() } ?: Long.MAX_VALUE
            if (next == Long.MAX_VALUE) return scheduler.cancel(JOB_REDRAW)
            if (scheduler.getPendingJob(JOB_REDRAW)?.extras?.getLong("at") == next) return
            scheduler.schedule(JobInfo.Builder(JOB_REDRAW, ComponentName(context, AgentWidgetJobService::class.java))
                .setExtras(PersistableBundle().apply { putLong("at", next) })
                .setMinimumLatency(next - now)
                .setOverrideDeadline(next - now + 1_000)
                .setPersisted(true)
                .build())
        }

        /** Refreshes one widget (or all) as soon as possible; repeated taps coalesce. */
        /** When a person asked each widget to refresh. In memory only: a new process draws the saved time again. */
        private val refreshing = java.util.concurrent.ConcurrentHashMap<String, Long>()

        internal fun isRefreshing(widgetId: String) = refreshing.containsKey(widgetId)

        /** Say so at once, as the time shown may not move: it can be when the data was last checked. */
        private fun showRefreshing(context: Context, widgetId: String) {
            val asked = android.os.SystemClock.elapsedRealtime()
            refreshing[widgetId] = asked
            AgentWidgetProvider.refreshAll(context, widgetId)
            endRefreshing(context, widgetId, asked, REFRESHING_MAX_MS)
        }

        internal fun refreshed(context: Context, widgetId: String) {
            val asked = refreshing[widgetId] ?: return
            val shown = android.os.SystemClock.elapsedRealtime() - asked
            endRefreshing(context, widgetId, asked, REFRESHING_MIN_MS - shown)
        }

        private fun endRefreshing(context: Context, widgetId: String, asked: Long, delay: Long) {
            android.os.Handler(context.mainLooper).postDelayed({
                if (refreshing.remove(widgetId, asked)) AgentWidgetProvider.refreshAll(context, widgetId)
            }, delay.coerceAtLeast(0))
        }

        fun refreshNow(context: Context, widgetId: String?, manual: Boolean = false, nonce: String? = null) =
            scheduleRefresh(context, widgetId, manual, nonce = nonce)

        /**
         * After a page save or Undo: one job per widget record, so saves on two widgets each refresh their own.
         * It reads the page and nothing else, so a save never runs a prompt or spends the widget's daily limit.
         * [keepError] is another save's failure, which this refresh must not clear before it has been seen.
         */
        private fun refreshAfterSave(context: Context, record: AgentWidgetRecord, keepError: String?) {
            val pending = scheduler(context)?.allPendingJobs.orEmpty().firstOrNull {
                it.id != JOB_ID_REFRESH_NOW && it.extras.getString(AgentWidgetProvider.EXTRA_NONCE) == record.nonce && !it.extras.containsKey(EXTRA_ACTION_KEY)
            }
            val scheduled = runCatching {
                scheduleRefresh(context, record.id, jobId = pending?.id ?: nextActionJobId(context), nonce = record.nonce, keepError = keepError, pageOnly = true)
            }.getOrDefault(false)
            if (!scheduled) {
                AgentWidgetStore.updateState(context, record.id, record.nonce) { it.copy(error = it.error ?: tr("Couldn't refresh. Tap to try again.")) }
                AgentWidgetProvider.refreshRecord(context, record.id)
            }
        }

        private fun scheduleRefresh(
            context: Context, widgetId: String?, manual: Boolean = false,
            jobId: Int = JOB_ID_REFRESH_NOW, nonce: String? = null, keepError: String? = null, pageOnly: Boolean = false,
        ): Boolean {
            val s = scheduler(context) ?: return false
            if (manual && widgetId != null) showRefreshing(context.applicationContext, widgetId)
            val extras = PersistableBundle().apply {
                widgetId?.let { putString(AgentWidgetProvider.EXTRA_WIDGET_ID, it) }
                nonce?.let { putString(AgentWidgetProvider.EXTRA_NONCE, it) }
                keepError?.let { putString(KEEP_ERROR, it) }
                putBoolean("manual", manual)
                if (pageOnly) putBoolean(PAGE_ONLY, true)
            }
            val local = AgentWidgetStore.all(context).any { (widgetId == null || it.id == widgetId) && it.spec.health.isNotEmpty() }
            val info = JobInfo.Builder(jobId, ComponentName(context, AgentWidgetJobService::class.java))
                .setRequiredNetworkType(if (local) JobInfo.NETWORK_TYPE_NONE else JobInfo.NETWORK_TYPE_ANY)
                .setExtras(extras)
                .setOverrideDeadline(1_000L)
                .build()
            return s.schedule(info) == JobScheduler.RESULT_SUCCESS
        }

        /** Reserve each key before scheduling so another tap cannot queue it twice. */
        fun runAction(context: Context, record: AgentWidgetRecord, block: AgentWidgetBlock.Button, placement: Int? = null) {
            val extras = PersistableBundle().apply {
                putString(AgentWidgetProvider.EXTRA_WIDGET_ID, record.id)
                putString(AgentWidgetProvider.EXTRA_NONCE, record.nonce)
                placement?.let { putInt(PLACEMENT, it) }
                putString(AgentWidgetProvider.EXTRA_BLOCK_ID, block.id)
                putString(EXTRA_ACTION_KEY, AgentWidgetLogic.actionKey(block.action))
            }
            val action = block.action as? AgentWidgetAction.Page
            val key = action?.key
            val started = System.currentTimeMillis()
            if (key != null) {
                var accepted = false
                AgentWidgetStore.update(context, record.id, record.nonce) { latest ->
                    if (latest.state.busy(key) || AgentWidgetLogic.button(latest, block.id) != block) return@update latest
                    accepted = true
                    val saving = latest.state.saving.filterValues { started - it in 0..AgentWidgetLogic.ACTION_STALE_MS }
                    val offers = latest.state.offers.filterValues { started - it in 0 until AgentWidgetLogic.UNDO_MS }
                    latest.copy(state = latest.state.copy(
                        saving = saving + (key to started), savedUntil = 0, error = null,
                        undoing = latest.state.undoing - key,
                        offers = if (action.undo == null) offers else offers + (AgentWidgetLogic.actionKey(action) to started),
                    ))
                }
                if (!accepted) return
                extras.putString(PAGE_KEY, key)
                extras.putLong(STARTED, started)
                scheduleRedraw(context)
                if (action.undo != null) {
                    // Android may defer the persisted job while idle.
                    android.os.Handler(context.mainLooper).postDelayed(
                        { AgentWidgetProvider.refreshRecord(context, record.id) }, AgentWidgetLogic.UNDO_MS,
                    )
                }
            }
            enqueue(context, record, extras)
        }

        /** The sign-in of [dashboardId] ended or was replaced: its widgets show what is saved, without the taps still waiting. */
        fun dropPending(context: Context, dashboardId: String?): Boolean {
            if (dashboardId == null) return true
            val old = AgentWidgetStore.all(context).filter { it.dashboardId.equals(dashboardId, ignoreCase = true) }.map { it.nonce }
            val dropped = AgentWidgetStore.dropPending(context, dashboardId)
            // Android keeps the queue apart from the widgets, so the taps go even if the new nonces couldn't be written.
            scheduler(context)?.run {
                allPendingJobs.filter { it.extras.containsKey(EXTRA_ACTION_KEY) && it.extras.getString(AgentWidgetProvider.EXTRA_NONCE) in old }
                    .forEach { cancel(it.id) }
            }
            scheduleRedraw(context)
            AgentWidgetProvider.refreshAll(context)
            return dropped
        }

        fun undo(context: Context, record: AgentWidgetRecord, action: AgentWidgetAction.Page, placement: Int) {
            val key = action.key
            val token = AgentWidgetLogic.actionKey(action)
            val started = record.state.offer(action) ?: return
            var accepted = false
            AgentWidgetStore.updateState(context, record.id, record.nonce) {
                if (it.offer(action) != started) return@updateState it
                accepted = true
                it.copy(offers = it.offers - token, undoing = it.undoing + (key to started))
            }
            if (!accepted) return
            enqueue(context, record, PersistableBundle().apply {
                putString(AgentWidgetProvider.EXTRA_WIDGET_ID, record.id)
                putString(AgentWidgetProvider.EXTRA_NONCE, record.nonce)
                putInt(PLACEMENT, placement)
                putString(EXTRA_ACTION_KEY, token)
                putString(PAGE_KEY, key)
                putLong(STARTED, started)
                putString(UNDO, action.undo)
                putString("page", action.page)
            })
        }

        private fun enqueue(context: Context, record: AgentWidgetRecord, extras: PersistableBundle) {
            val key = extras.getString(PAGE_KEY)
            val info = JobInfo.Builder(nextActionJobId(context), ComponentName(context, AgentWidgetJobService::class.java))
                .setPersisted(key != null)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setExtras(extras)
                .setOverrideDeadline(1_000L)
                .build()
            val scheduled = runCatching { scheduler(context)?.schedule(info) }.getOrNull()
            if (key != null && scheduled != JobScheduler.RESULT_SUCCESS) {
                finishPage(context, record, key, extras, tr("Couldn't start the save"))
            }
        }

        internal suspend fun savePage(context: Context, app: ConduitApp, extras: PersistableBundle) {
            val id = extras.getString(AgentWidgetProvider.EXTRA_WIDGET_ID) ?: return
            val key = extras.getString(PAGE_KEY) ?: return
            var writing = false
            try {
                writes[key.hashCode() and 63].withLock {
                    writing = true
                    writePage(context, app, extras, id, key)
                }
            } catch (e: CancellationException) {
                // Stopped while waiting its turn: free the button.
                val record = AgentWidgetStore.get(context, id)?.takeIf { it.nonce == extras.getString(AgentWidgetProvider.EXTRA_NONCE) }
                if (!writing && record != null) finishPage(context, record, key, extras, tr("Save interrupted"))
                throw e
            }
        }

        private suspend fun writePage(context: Context, app: ConduitApp, extras: PersistableBundle, id: String, key: String) {
            val undo = extras.getString(UNDO)
            val record = AgentWidgetStore.get(context, id) ?: return
            val pending = if (undo == null) record.state.saving else record.state.undoing
            if (record.nonce != extras.getString(AgentWidgetProvider.EXTRA_NONCE) || pending[key] != extras.getLong(STARTED)) return
            var error: String? = tr("Save interrupted")
            var page: String? = null
            try {
                if (!record.owns(extras)) return
                val blockId = extras.getString(AgentWidgetProvider.EXTRA_BLOCK_ID).orEmpty()
                val action = if (undo != null) {
                    AgentWidgetAction.Page(extras.getString("page") ?: return, key, undo, null)
                } else AgentWidgetLogic.button(record, blockId)?.action as? AgentWidgetAction.Page
                if (action?.key != key || (undo == null && AgentWidgetLogic.actionKey(action) != extras.getString(EXTRA_ACTION_KEY))) {
                    error = tr("Changed — tap again")
                    return
                }
                val pages = AgentWidgetRefresh.pages(app, record)
                if (pages == null) {
                    error = if (app.appLock.locked.value) tr("Unlock Conduit to save")
                    else AgentWidgetRefresh.pageAccessError(app, record)
                    return
                }
                // The sign-in may have been replaced since the record was read.
                if (AgentWidgetStore.get(context, id)?.nonce != record.nonce) return
                pages.save(action.page, key, JsonPrimitive(action.value))
                page = action.page
                error = null
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                error = when ((e as? DashboardHttpException)?.status) {
                    0 -> tr("Can't reach the dashboard")
                    401, 403 -> tr("No permission to save")
                    404 -> tr("Page not found")
                    else -> tr("The page didn't accept the save")
                }
            } finally {
                finishPage(context, record, key, extras, error, page)
            }
        }

        /** [saved] is the page a successful save or Undo changed. */
        private fun finishPage(
            context: Context, record: AgentWidgetRecord, key: String, extras: PersistableBundle, error: String?, saved: String? = null,
        ) {
            val started = extras.getLong(STARTED)
            var refresh = false
            var keepError: String? = null
            // Still under the key's lock, so an older choice on another widget of this page can't write after this one.
            val retired = mutableListOf<AgentWidgetRecord>()
            val choice = saved?.let { AgentWidgetLogic.pageKey(it, key) }
            // In the same write as the rest, so the page is read again even if the app stops here.
            fun owed(other: AgentWidgetRecord) =
                if (saved == null || !other.sharesPages(record) || other.spec.binding != AgentWidgetBinding.Page(saved)) other
                else other.copy(state = other.state.copy(reread = maxOf(System.currentTimeMillis(), other.state.reread + 1)))
            fun retireOlder(stored: AgentWidgetRecord): AgentWidgetRecord {
                val other = owed(stored)
                if (choice == null || !other.savesTo(record, saved)) return other
                val state = other.state
                val next = state.copy(
                    saving = state.saving.filterNot { (k, at) -> k == key && at <= started },
                    undoing = state.undoing.filterNot { (k, at) -> k == key && at <= started },
                    offers = state.offers.filterNot { (token, at) -> token.startsWith(choice) && at <= started },
                )
                if (next == state) return other
                return other.copy(state = next).also { retired += it }
            }
            AgentWidgetStore.update(context, record.id, record.nonce, ::retireOlder) { stored ->
                val latest = owed(stored)
                val state = latest.state
                if (extras.containsKey(UNDO)) {
                    // A later tap may own the key by now, but an Undo that was saved still changed the page.
                    val owned = state.undoing[key] == started
                    if (!owned && error != null) return@update latest
                    refresh = error == null && latest.spec.binding is AgentWidgetBinding.Page
                    // If Undo ran first, retire its own queued save before releasing the lock, not a later tap's.
                    return@update latest.copy(state = state.copy(
                        undoing = if (owned) state.undoing - key else state.undoing,
                        saving = if (error == null && state.saving[key] == started) state.saving - key else state.saving,
                        hidden = if (error == null) state.hidden - key else state.hidden,
                        error = if (error == null) null else trf("Couldn't undo. %s", error),
                    ))
                }
                // This widget's older choices for the same key have been replaced too.
                val undoing = if (choice == null) state.undoing else state.undoing.filterNot { (k, at) -> k == key && at < started }
                val offers = if (choice == null) state.offers
                else state.offers.filterNot { (offer, at) -> offer.startsWith(choice) && at < started }
                // An edit drops the save it interrupted, but a page that took it still needs reading again.
                refresh = error == null && latest.spec.binding is AgentWidgetBinding.Page && key !in undoing
                keepError = state.error
                if (state.saving[key] != started) return@update latest.copy(state = state.copy(undoing = undoing, offers = offers))
                val now = System.currentTimeMillis()
                val hidden = state.hidden.filterValues { it > now }.toMutableMap()
                if (error == null) {
                    val listed = key in AgentWidgetLogic.listedKeys(latest.spec, state.data ?: latest.spec.data)
                    hidden[key] = now + if (listed) AgentWidgetLogic.HIDE_MS else 1_000L
                }
                val token = extras.getString(EXTRA_ACTION_KEY).orEmpty()
                val standalone = latest.spec.blocks.any { it.id == extras.getString(AgentWidgetProvider.EXTRA_BLOCK_ID) }
                latest.copy(state = state.copy(
                    savedUntil = if (standalone && error == null && token !in state.offers) now + 4_000 else 0,
                    saving = state.saving - key, hidden = hidden, error = error ?: state.error,
                    undoing = undoing, offers = if (choice == null) offers - token else offers,
                ))
            }
            AgentWidgetProvider.refreshRecord(context, record.id)
            for (other in retired) AgentWidgetProvider.refreshAll(context, other.id)
            // What other widgets show of the page is out of date too.
            for (other in AgentWidgetStore.all(context)) {
                if (saved != null && other.nonce != record.nonce && other.placements.isNotEmpty() && other.sharesPages(record) &&
                    other.spec.binding == AgentWidgetBinding.Page(saved)) refreshAfterSave(context, other, other.state.error)
            }
            if (refresh) refreshAfterSave(context, record, keepError)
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
