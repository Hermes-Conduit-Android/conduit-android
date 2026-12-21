package app.conduit.android.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * On-device storage for agent-built widgets: one JSON list in its own
 * preferences file. Records are small and few, so the whole list is
 * rewritten on each change. Every read-modify-write goes through one
 * synchronized [update], so a refresh can't roll back a counter tap or a
 * call reservation made while it was waiting on the network.
 */
object AgentWidgetStore {
    private const val PREFS_NAME = "conduit_agent_widgets"
    private const val KEY_RECORDS = "records"
    private const val KEY_RECORDS_V2 = "records_v2"
    private const val KEY_PENDING_PIN = "pending_pin"
    private const val KEY_CONFIRM_PREFIX = "confirm:"
    private const val KEY_CARD_PREFIX = "card:"

    private val _revision = MutableStateFlow(0L)

    /** Bumps on every change, so open screens and cards can re-read. */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    @Volatile
    private var cachedRecords: List<AgentWidgetRecord> = emptyList()

    /** Latest in-memory snapshot of widgets for [dashboardId], readable without a Context (e.g. from ChatViewModel). */
    fun cachedForDashboard(dashboardId: String?): List<AgentWidgetRecord> {
        val target = dashboardId?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        return cachedRecords.filter { it.dashboardId.equals(target, ignoreCase = true) }
    }

    private val _refreshFinished = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** Each requested refresh that ended, by widget id, even if it committed nothing (e.g. the dashboard switched). */
    val refreshFinished: StateFlow<Map<String, Long>> = _refreshFinished.asStateFlow()

    fun noteRefreshFinished(widgetId: String) {
        _refreshFinished.update { it + (widgetId to ((it[widgetId] ?: 0L) + 1L)) }
    }

    @Synchronized
    fun all(context: Context): List<AgentWidgetRecord> {
        val p = prefs(context)
        val raw = if (p.contains(KEY_RECORDS_V2)) p.getString(KEY_RECORDS_V2, null) else p.getString(KEY_RECORDS, null)
        return AgentWidgetCodec.decodeList(raw).also { cachedRecords = it }
    }

    @Synchronized
    fun get(context: Context, id: String): AgentWidgetRecord? =
        all(context).firstOrNull { it.id == id }

    @Synchronized
    fun recordForAppWidget(context: Context, appWidgetId: Int): AgentWidgetRecord? =
        all(context).firstOrNull { it.appWidgetId == appWidgetId }

    /**
     * The record on [dashboardId] with this exact spec (ignoring its id), so a
     * chat card re-created after collapsing or scrolling finds what it saved.
     */
    @Synchronized
    fun findBySpec(context: Context, spec: AgentWidgetSpec, dashboardId: String): AgentWidgetRecord? =
        all(context).firstOrNull {
            it.dashboardId.equals(dashboardId, ignoreCase = true) && it.spec.copy(id = null) == spec.copy(id = null)
        }

    /**
     * The record a chat card saved, keyed by its message and segment, so a card
     * re-created after Show less / Show more still finds it after an edit.
     */
    @Synchronized
    fun cardRecordId(context: Context, key: String): String? =
        prefs(context).getString(KEY_CARD_PREFIX + key, null)

    @Synchronized
    fun rememberCardRecordId(context: Context, key: String, id: String) {
        prefs(context).edit().putString(KEY_CARD_PREFIX + key, id).apply()
    }

    /** Applies [change] to the latest stored copy of one record; returns the result, or null when it's gone. */
    @Synchronized
    fun update(
        context: Context,
        id: String,
        nonce: String? = null,
        change: (AgentWidgetRecord) -> AgentWidgetRecord,
    ): AgentWidgetRecord? {
        val records = all(context)
        val current = records.firstOrNull { it.id == id && (nonce == null || it.nonce == nonce) } ?: return null
        val next = change(current)
        write(context, records.map { if (it.id == id) next else it })
        return next
    }

    /**
     * Creates a widget from [spec], or updates [existingId] (the card's own
     * saved record) or the widget the spec names. An update only ever
     * touches a widget saved on the same dashboard: a spec naming another
     * dashboard's widget becomes a new widget instead of taking it over.
     */
    @Synchronized
    fun createOrUpdate(
        context: Context,
        spec: AgentWidgetSpec,
        dashboardId: String,
        profile: String,
        existingId: String? = null,
        now: Long = System.currentTimeMillis(),
    ): AgentWidgetRecord {
        val records = all(context)
        val existing = (existingId ?: spec.id)?.let { id -> records.firstOrNull { it.id == id } }
            ?.takeIf { it.dashboardId.equals(dashboardId, ignoreCase = true) }
        if (existing != null) {
            val updatedSpec = spec.copy(id = existing.id)
            val updated = existing.copy(
                spec = updatedSpec,
                profile = profile.ifBlank { "default" },
                state = AgentWidgetLogic.carryState(existing.spec, updatedSpec, existing.state),
            )
            write(context, records.map { if (it.id == existing.id) updated else it })
            return updated
        }
        val id = spec.id?.takeIf(AgentWidgetParse::isSafeId)
            ?.takeIf { candidate -> records.none { it.id == candidate } }
            ?: AgentWidgetLogic.newId()
        val record = AgentWidgetRecord(
            id = id,
            spec = spec.copy(id = id),
            dashboardId = dashboardId,
            profile = profile.ifBlank { "default" },
            createdAt = now,
            nonce = AgentWidgetLogic.newId(),
        )
        write(context, records + record)
        return record
    }

    /** Replaces a widget's spec after an edit; resolved content whose source changed is dropped. */
    fun updateSpec(context: Context, id: String, spec: AgentWidgetSpec): AgentWidgetRecord? =
        update(context, id) { record ->
            val next = spec.copy(id = id)
            record.copy(spec = next, state = AgentWidgetLogic.carryState(record.spec, next, record.state))
        }

    fun updateState(
        context: Context,
        id: String,
        nonce: String? = null,
        change: (AgentWidgetState) -> AgentWidgetState,
    ): AgentWidgetRecord? = update(context, id, nonce) { it.copy(state = change(it.state)) }

    /**
     * Counts one agent call against today's cap before it is sent, so an
     * interrupted job can't spend the same allowance twice. False at the cap.
     */
    @Synchronized
    fun reserveCall(context: Context, id: String, nonce: String? = null, now: Long? = null): Boolean {
        // The clock is read under the lock, so a wait across midnight can't misdate it.
        val today = AgentWidgetLogic.today(now ?: System.currentTimeMillis())
        val record = get(context, id)?.takeIf { nonce == null || it.nonce == nonce } ?: return false
        if (!AgentWidgetLogic.canCall(record.state, today)) return false
        update(context, id, nonce) { it.copy(state = AgentWidgetLogic.recordCall(it.state, today)) }
        return true
    }

    /** Ties a widget record to the launcher's appWidgetId; one record per placement. */
    @Synchronized
    fun bind(context: Context, appWidgetId: Int, widgetId: String, nonce: String? = null) {
        val records = all(context)
        if (records.none { it.id == widgetId && (nonce == null || it.nonce == nonce) }) return
        val next = records.map { record ->
            when {
                record.id == widgetId -> record.copy(appWidgetId = appWidgetId)
                record.appWidgetId == appWidgetId -> record.copy(appWidgetId = null)
                else -> record
            }
        }
        prefs(context).edit().remove(KEY_PENDING_PIN).apply()
        write(context, next)
    }

    /** The widget the chat card just asked the launcher to place, so the new placement gets that one. */
    @Synchronized
    fun setPendingPin(context: Context, widgetId: String) {
        prefs(context).edit().putString(KEY_PENDING_PIN, widgetId).apply()
    }

    /**
     * Binds a new placement to the widget the card asked to pin, else to the
     * newest unplaced record (the launcher's own widget picker).
     */
    @Synchronized
    fun bindUnplaced(context: Context, appWidgetId: Int): AgentWidgetRecord? {
        recordForAppWidget(context, appWidgetId)?.let { return it }
        val unplaced = all(context).filter { it.appWidgetId == null }
        val pending = prefs(context).getString(KEY_PENDING_PIN, null)
        val candidate = unplaced.firstOrNull { it.id == pending } ?: unplaced.maxByOrNull { it.createdAt } ?: return null
        bind(context, appWidgetId, candidate.id)
        return get(context, candidate.id)
    }

    @Synchronized
    fun delete(context: Context, id: String) {
        write(context, all(context).filterNot { it.id == id })
    }

    /** The launcher removed a placement: the record stays (its page can re-pin it) but stops refreshing. */
    @Synchronized
    fun unbindAppWidget(context: Context, appWidgetId: Int) {
        val records = all(context)
        write(context, records.map { if (it.appWidgetId == appWidgetId) it.copy(appWidgetId = null) else it })
    }

    /**
     * Arms "Tap again" for one exact action on one placement. The key holds
     * the placement, widget, block and a hash of the prompt, separated by a
     * character ids can't contain, so an edited prompt needs its own taps.
     */
    @Synchronized
    fun armConfirm(context: Context, key: String, now: Long = System.currentTimeMillis()) {
        prefs(context).edit().putLong(KEY_CONFIRM_PREFIX + key, now).apply()
        _revision.value++
    }

    /** Whether an action is waiting for its second tap. */
    @Synchronized
    fun isConfirmArmed(context: Context, key: String, now: Long = System.currentTimeMillis()): Boolean {
        val armedAt = prefs(context).getLong(KEY_CONFIRM_PREFIX + key, 0L)
        return armedAt > 0L && now - armedAt in 0..AgentWidgetLogic.CONFIRM_WINDOW_MS
    }

    /** True when the action was armed within the confirm window; clears the arm either way. */
    @Synchronized
    fun consumeConfirm(context: Context, key: String, now: Long = System.currentTimeMillis()): Boolean {
        val armed = isConfirmArmed(context, key, now)
        prefs(context).edit().remove(KEY_CONFIRM_PREFIX + key).apply()
        return armed
    }

    fun confirmKey(appWidgetId: Int, widgetId: String, blockId: String, action: AgentWidgetAction.Prompt): String =
        confirmKey(appWidgetId, widgetId, blockId, action.prompt, action.confirm)

    fun confirmKey(appWidgetId: Int, widgetId: String, blockId: String, prompt: String, confirm: String?): String =
        listOf(appWidgetId.toString(), widgetId, blockId, AgentWidgetLogic.actionKey(prompt, confirm)).joinToString(":")

    private fun write(context: Context, records: List<AgentWidgetRecord>) {
        cachedRecords = records
        prefs(context).edit().putString(KEY_RECORDS_V2, AgentWidgetCodec.encodeList(records)).apply()
        _revision.value++
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
