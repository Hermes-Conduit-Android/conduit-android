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
    private const val KEY_PENDING_PIN = "pending_pin"
    private const val KEY_CONFIRM_PREFIX = "confirm:"
    private const val KEY_CARD_PREFIX = "card:"

    private val _revision = MutableStateFlow(0L)

    /** Bumps on every change, so open screens and cards can re-read. */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    private val _refreshFinished = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** Each requested refresh that ended, by widget id, even if it committed nothing (e.g. the dashboard switched). */
    val refreshFinished: StateFlow<Map<String, Long>> = _refreshFinished.asStateFlow()

    fun noteRefreshFinished(widgetId: String) {
        _refreshFinished.update { it + (widgetId to ((it[widgetId] ?: 0L) + 1L)) }
    }

    /** The stored text and its records: one redraw reads them many times, on the main thread. */
    private var decoded: Pair<String, List<AgentWidgetRecord>>? = null

    @Synchronized
    fun all(context: Context): List<AgentWidgetRecord> {
        val raw = prefs(context).getString(KEY_RECORDS, null) ?: return emptyList()
        decoded?.let { (text, records) -> if (text == raw) return records }
        return AgentWidgetCodec.decodeList(raw).also { decoded = raw to it }
    }

    @Synchronized
    fun get(context: Context, id: String): AgentWidgetRecord? =
        all(context).firstOrNull { it.id == id }

    @Synchronized
    fun recordForAppWidget(context: Context, appWidgetId: Int): AgentWidgetRecord? =
        all(context).firstOrNull { appWidgetId in it.placements }

    /**
     * The record on [dashboardId] with this exact spec (ignoring its id), so a
     * chat card re-created after collapsing or scrolling finds what it saved.
     */
    @Synchronized
    fun findBySpec(context: Context, spec: AgentWidgetSpec, dashboardId: String): AgentWidgetRecord? =
        all(context).firstOrNull {
            it.dashboardId.equals(dashboardId, ignoreCase = true) && it.spec.copy(id = null) == spec.copy(id = null, truncated = false)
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

    /**
     * Applies [change] to the latest stored copy of one record, then [others] to the rest in the same write.
     * Returns the changed record, or null when it's gone; [others] still applies then.
     */
    @Synchronized
    fun update(
        context: Context,
        id: String,
        nonce: String? = null,
        others: (AgentWidgetRecord) -> AgentWidgetRecord = { it },
        change: (AgentWidgetRecord) -> AgentWidgetRecord,
    ): AgentWidgetRecord? {
        val records = all(context)
        val current = records.firstOrNull { it.id == id && (nonce == null || it.nonce == nonce) }
        val next = current?.let(change)
        if (current != null && next != null) dropOldPictures(context, current, next)
        val changed = records.map { if (it === current) next ?: it else others(it) }
        if (current != null || changed != records) write(context, changed)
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
            val newProfile = profile.ifBlank { "default" }
            val updated = existing.copy(
                spec = updatedSpec,
                profile = newProfile,
                state = AgentWidgetLogic.stateAfterSaving(existing, updatedSpec, newProfile),
                // A refresh or a button prompt still running for another profile must not write into this one.
                nonce = if (newProfile == existing.profile) existing.nonce else AgentWidgetLogic.newId(),
            )
            dropOldPictures(context, existing, updated)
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
     * Drops what was tapped on [dashboardId]'s widgets and hasn't finished: the sign-in it was meant for has ended.
     * The new nonce ends every job still queued or running. False when that couldn't be written.
     */
    @Synchronized
    fun dropPending(context: Context, dashboardId: String): Boolean {
        val records = all(context)
        if (records.none { it.dashboardId.equals(dashboardId, ignoreCase = true) }) return true
        val next = records.map { record ->
            if (!record.dashboardId.equals(dashboardId, ignoreCase = true)) return@map record
            val state = record.state
            record.copy(nonce = AgentWidgetLogic.newId(), state = state.copy(
                saving = emptyMap(), undoing = emptyMap(), offers = emptyMap(), savedUntil = 0, running = emptyMap(),
                values = state.values + state.running.mapValues { tr("Interrupted — check the chat") },
            ))
        }
        val written = prefs(context).edit().putString(KEY_RECORDS, AgentWidgetCodec.encodeList(next)).commit()
        _revision.value++
        return written
    }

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
    fun bind(context: Context, appWidgetId: Int, widgetId: String, nonce: String? = null): AgentWidgetRecord? {
        val records = all(context)
        val widget = records.firstOrNull { it.id == widgetId && (nonce == null || it.nonce == nonce) } ?: return null
        val placed = widget.copy(placements = widget.placements + appWidgetId)
        val next = records.map { record ->
            when {
                record.id == widgetId -> placed
                appWidgetId in record.placements -> record.copy(placements = record.placements - appWidgetId)
                else -> record
            }
        }
        prefs(context).edit().remove(KEY_PENDING_PIN).apply()
        write(context, next)
        return placed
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
        val unplaced = all(context).filter { it.placements.isEmpty() }
        val pending = prefs(context).getString(KEY_PENDING_PIN, null)
        val candidate = unplaced.firstOrNull { it.id == pending } ?: unplaced.maxByOrNull { it.createdAt } ?: return null
        return bind(context, appWidgetId, candidate.id)
    }

    @Synchronized
    fun delete(context: Context, id: String) {
        write(context, all(context).filterNot { it.id == id })
        if (AgentWidgetParse.isSafeId(id)) pictureDir(context, id).deleteRecursively()
    }

    /** Only the last removal stops background refreshes. */
    @Synchronized
    fun unbindAppWidget(context: Context, appWidgetId: Int) {
        val records = all(context)
        write(context, records.map { it.copy(placements = it.placements - appWidgetId) })
    }

    /**
     * Arms "Tap again" for one exact action on one placement. The key holds
     * the placement, widget, its nonce, block and a hash of the prompt, separated by
     * a character ids can't contain, so an edited prompt or another profile needs its own taps.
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

    /** When the next "Tap again" runs out, so its button can get its own label back. */
    fun nextConfirmExpiry(context: Context, now: Long): Long? = prefs(context).all.entries
        .mapNotNull { (key, at) -> (at as? Long)?.takeIf { key.startsWith(KEY_CONFIRM_PREFIX) } }
        .map { it + AgentWidgetLogic.CONFIRM_WINDOW_MS + 1 }.filter { it > now }.minOrNull()

    /** True when the action was armed within the confirm window; clears the arm either way. */
    @Synchronized
    fun consumeConfirm(context: Context, key: String, now: Long = System.currentTimeMillis()): Boolean {
        val armed = isConfirmArmed(context, key, now)
        prefs(context).edit().remove(KEY_CONFIRM_PREFIX + key).apply()
        return armed
    }

    fun confirmKey(appWidgetId: Int, record: AgentWidgetRecord, blockId: String, action: AgentWidgetAction): String =
        listOf(appWidgetId.toString(), record.id, record.nonce, blockId, AgentWidgetLogic.actionKey(action)).joinToString(":")

    private fun write(context: Context, records: List<AgentWidgetRecord>) {
        prefs(context).edit().putString(KEY_RECORDS, AgentWidgetCodec.encodeList(records)).apply()
        _revision.value++
    }

    /** Other edits keep the files, so the widget still has its pictures offline. */
    private fun dropOldPictures(context: Context, old: AgentWidgetRecord, new: AgentWidgetRecord) {
        if (old.profile != new.profile || old.spec.pictures != new.spec.pictures) pictureDir(context, old.id).deleteRecursively()
    }

    internal fun pictureDir(context: Context, id: String) = java.io.File(context.cacheDir, "widget-$id")

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
