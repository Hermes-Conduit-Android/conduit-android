package app.conduit.android.data

import android.content.Context

/**
 * On-device storage for agent-built widgets: one JSON list in the same
 * `conduit_device`-style preferences the other device-only choices use.
 * Records are small and few, so the whole list is rewritten on each change.
 */
object AgentWidgetStore {
    private const val PREFS_NAME = "conduit_agent_widgets"
    private const val KEY_RECORDS = "records"
    private const val KEY_CONFIRM_PREFIX = "confirm_"

    @Synchronized
    fun all(context: Context): List<AgentWidgetRecord> =
        AgentWidgetCodec.decodeList(prefs(context).getString(KEY_RECORDS, null))

    @Synchronized
    fun get(context: Context, id: String): AgentWidgetRecord? =
        all(context).firstOrNull { it.id == id }

    @Synchronized
    fun recordForAppWidget(context: Context, appWidgetId: Int): AgentWidgetRecord? =
        all(context).firstOrNull { it.appWidgetId == appWidgetId }

    @Synchronized
    fun save(context: Context, record: AgentWidgetRecord) {
        val records = all(context)
        val index = records.indexOfFirst { it.id == record.id }
        val next = if (index >= 0) records.toMutableList().also { it[index] = record } else records + record
        write(context, next)
    }

    /**
     * Creates a widget from [spec], or updates the existing widget when the
     * spec names one (the agent's edit flow keeps the same id). State follows
     * the widget across edits; the next refresh fills any new bindings.
     */
    @Synchronized
    fun createOrUpdate(
        context: Context,
        spec: AgentWidgetSpec,
        dashboardId: String,
        profile: String,
        now: Long = System.currentTimeMillis(),
    ): AgentWidgetRecord {
        val records = all(context)
        val existing = spec.id?.let { id -> records.firstOrNull { it.id == id } }
        if (existing != null) {
            val updated = existing.copy(spec = spec.copy(id = existing.id), dashboardId = dashboardId, profile = profile)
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
        )
        write(context, records + record)
        return record
    }

    @Synchronized
    fun updateSpec(context: Context, id: String, spec: AgentWidgetSpec) {
        val record = get(context, id) ?: return
        save(context, record.copy(spec = spec.copy(id = id)))
    }

    @Synchronized
    fun updateState(context: Context, id: String, state: AgentWidgetState) {
        val record = get(context, id) ?: return
        save(context, record.copy(state = state))
    }

    /** Ties a widget record to the launcher's appWidgetId; one record per placement. */
    @Synchronized
    fun bind(context: Context, appWidgetId: Int, widgetId: String) {
        val records = all(context)
        val next = records.map { record ->
            when {
                record.id == widgetId -> record.copy(appWidgetId = appWidgetId)
                record.appWidgetId == appWidgetId -> record.copy(appWidgetId = null)
                else -> record
            }
        }
        write(context, next)
    }

    /** Binds a launcher-added generic widget to the newest unplaced record, if one exists. */
    @Synchronized
    fun bindUnplaced(context: Context, appWidgetId: Int): AgentWidgetRecord? {
        recordForAppWidget(context, appWidgetId)?.let { return it }
        val candidate = all(context).filter { it.appWidgetId == null }.maxByOrNull { it.createdAt } ?: return null
        bind(context, appWidgetId, candidate.id)
        return get(context, candidate.id)
    }

    @Synchronized
    fun delete(context: Context, id: String) {
        write(context, all(context).filterNot { it.id == id })
    }

    @Synchronized
    fun deleteByAppWidget(context: Context, appWidgetId: Int) {
        val records = all(context)
        val next = records.map { if (it.appWidgetId == appWidgetId) it.copy(appWidgetId = null) else it }
        write(context, next)
    }

    /** Arms the "Tap again" check for a destructive action; returns false when it was not armed. */
    @Synchronized
    fun armConfirm(context: Context, widgetId: String, blockId: String, now: Long = System.currentTimeMillis()) {
        prefs(context).edit().putLong(KEY_CONFIRM_PREFIX + widgetId + "_" + blockId, now).apply()
    }

    /** Whether a destructive action is waiting for its second tap. */
    @Synchronized
    fun isConfirmArmed(
        context: Context,
        widgetId: String,
        blockId: String,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val armedAt = prefs(context).getLong(KEY_CONFIRM_PREFIX + widgetId + "_" + blockId, 0L)
        return armedAt > 0L && now - armedAt in 0..AgentWidgetLogic.CONFIRM_WINDOW_MS
    }

    /** True when the action was armed within the confirm window; clears the arm either way. */
    @Synchronized
    fun consumeConfirm(
        context: Context,
        widgetId: String,
        blockId: String,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val key = KEY_CONFIRM_PREFIX + widgetId + "_" + blockId
        val armedAt = prefs(context).getLong(key, 0L)
        if (armedAt > 0L) prefs(context).edit().remove(key).apply()
        return armedAt > 0L && now - armedAt in 0..AgentWidgetLogic.CONFIRM_WINDOW_MS
    }

    private fun write(context: Context, records: List<AgentWidgetRecord>) {
        prefs(context).edit().putString(KEY_RECORDS, AgentWidgetCodec.encodeList(records)).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
