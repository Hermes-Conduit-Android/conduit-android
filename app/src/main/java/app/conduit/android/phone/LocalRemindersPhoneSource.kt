package app.conduit.android.phone

import app.conduit.android.location.LocationIds
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.ZoneId

/**
 * Private encrypted local Android reminders store implementing [PhoneRemindersSource]
 * under the exact `conduit-phone-v1` `r_<hash>` schema.
 */
class LocalRemindersPhoneSource(
    private val loadRaw: () -> String?,
    private val saveRaw: (String) -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val onChanged: () -> Unit = {},
) : PhoneRemindersSource {

    @Serializable
    data class StoredReminder(
        val nativeId: String,
        val listId: String = DEFAULT_LIST_NATIVE_ID,
        val title: String,
        val priority: Int = 0,
        val completed: Boolean = false,
        val completedAtMillis: Long? = null,
        val dueText: String? = null,
        val dueAllDay: Boolean = false,
        val notes: String? = null,
        val url: String? = null,
        val createdAtMillis: Long = 0L,
    ) {
        val sharedId: String get() = reminderId(nativeId)

        fun toWireJson(details: Boolean, zone: ZoneId): JsonObject = buildJsonObject {
            put("id", sharedId); put("list_id", listSharedId(listId)); put("title", title.take(200))
            put("priority", priority.coerceIn(0, 9)); put("completed", completed); put("recurring", false)
            if (!dueText.isNullOrBlank()) { put("due", dueText); put("due_all_day", dueAllDay) }
            if (completed && completedAtMillis != null) put("completed_at", PhoneDates.format(completedAtMillis, zone))
            if (details) {
                notes?.takeIf { it.isNotEmpty() }?.let { put("notes", it.take(PhoneSyncLimits.NOTES_CHARS)) }
                url?.takeIf { it.isNotEmpty() && it.length <= PhoneSyncLimits.URL_CHARS }?.let { put("url", it) }
            }
        }
    }

    private val lock = Any()
    private val items: MutableList<StoredReminder> = loadRaw()?.takeIf { it.isNotBlank() }
        ?.let { runCatching { phoneStoreJson.decodeFromString<List<StoredReminder>>(it) }.getOrNull() }
        .orEmpty().toMutableList()

    override val authorized: Boolean = true
    fun all(): List<StoredReminder> = synchronized(lock) { items.sortedBy { it.completed } }

    fun setCompleted(sharedId: String, completed: Boolean) = mutate { draft ->
        val idx = findIndexIn(draft, sharedId)
        val cur = draft[idx]
        if (cur.completed == completed) return@mutate false
        draft[idx] = cur.copy(completed = completed, completedAtMillis = if (completed) now() else null)
        true
    }

    fun delete(sharedId: String) = mutate { draft -> draft.removeAt(findIndexIn(draft, sharedId)); true }

    override fun lists(): List<JsonObject> = listOf(
        buildJsonObject {
            put("id", defaultListSharedId); put("title", DEFAULT_LIST_TITLE); put("kind", "reminder")
            put("color", DEFAULT_LIST_COLOR); put("source", DEFAULT_LIST_SOURCE)
            put("writable", true); put("shared", false); put("default", true)
        },
    )

    override suspend fun reminders(
        hidden: Set<String>, details: Boolean, completedSinceMillis: Long, limit: Int,
    ): List<JsonObject> = synchronized(lock) {
        if (DEFAULT_LIST_NATIVE_ID in hidden) return@synchronized emptyList()
        val z = zone()
        items.filter { !it.completed || (it.completedAtMillis ?: 0L) >= completedSinceMillis }
            .sortedBy { it.completed }
            .take(limit)
            .map { it.toWireJson(details, z) }
    }

    override suspend fun apply(change: PhoneChange): String {
        if (change.fields.locationAlarmName != null) throw PhoneCalendarSourceError.LocationAlarm()
        val f = change.fields
        return mutate { draft ->
            when (change.kind) {
                PhoneChange.Kind.ADD_REMINDER -> {
                    val (due, allDay) = formatDue(f, null, false)
                    val done = f.completed ?: false
                    StoredReminder(
                        nativeId = LocationIds.hex(16),
                        title = f.title ?: throw PhoneCalendarSourceError.NotFound(),
                        priority = (f.priority ?: 0).coerceIn(0, 9),
                        completed = done, completedAtMillis = if (done) now() else null,
                        dueText = due, dueAllDay = allDay, notes = f.notes, url = f.url, createdAtMillis = now(),
                    ).also(draft::add).sharedId
                }
                PhoneChange.Kind.UPDATE_REMINDER, PhoneChange.Kind.COMPLETE_REMINDER -> {
                    val idx = findIndexIn(draft, change.reminderId)
                    val cur = draft[idx]
                    val isComplete = change.kind == PhoneChange.Kind.COMPLETE_REMINDER
                    if (!isComplete && f.listId != null && nativeListId(f.listId) == null) throw PhoneCalendarSourceError.NoSuchCalendar()
                    val done = f.completed ?: if (isComplete) true else cur.completed
                    val doneAt = when {
                        done && !cur.completed -> now()
                        !done -> null
                        else -> cur.completedAtMillis
                    }
                    val (due, allDay) = if (isComplete) cur.dueText to cur.dueAllDay else formatDue(f, cur.dueText, cur.dueAllDay)
                    draft[idx] = cur.copy(
                        title = if (isComplete) cur.title else (f.title ?: cur.title),
                        priority = if (isComplete) cur.priority else (f.priority ?: cur.priority).coerceIn(0, 9),
                        completed = done, completedAtMillis = doneAt, dueText = due, dueAllDay = allDay,
                        notes = if (isComplete) cur.notes else (f.notes ?: cur.notes),
                        url = if (isComplete) cur.url else (f.url ?: cur.url),
                    )
                    cur.sharedId
                }
                PhoneChange.Kind.DELETE_REMINDER -> draft.removeAt(findIndexIn(draft, change.reminderId)).sharedId
                else -> throw PhoneCalendarSourceError.NotFound()
            }
        }
    }

    override suspend fun removeAdded(itemId: String) {
        mutate { draft -> draft.removeAt(findIndexIn(draft, itemId)) }
    }

    override fun listTitle(id: String?): String = DEFAULT_LIST_TITLE
    override fun nativeListId(forShared: String): String? =
        if (forShared == defaultListSharedId) DEFAULT_LIST_NATIVE_ID else null

    private inline fun <T> mutate(block: (MutableList<StoredReminder>) -> T): T {
        var changed = false
        val result = synchronized(lock) {
            val draft = items.toMutableList()
            val out = block(draft)
            if (draft != items) {
                check(saveRaw(phoneStoreJson.encodeToString(draft.toList()))) { "Couldn't save reminders." }
                items.clear()
                items.addAll(draft)
                changed = true
            }
            out
        }
        if (changed) onChanged()
        return result
    }

    private fun formatDue(f: PhoneChangeFields, existingDue: String?, existingAllDay: Boolean): Pair<String?, Boolean> {
        val ms = f.dueMillis ?: return existingDue to existingAllDay
        val allDay = f.dueAllDay ?: (f.dueText?.trim()?.length == 10)
        return if (allDay) {
            (f.dueText?.trim()?.takeIf { it.length == 10 } ?: PhoneDates.day(ms, zone())) to true
        } else {
            PhoneDates.format(ms, zone()) to false
        }
    }

    private fun findIndexIn(list: List<StoredReminder>, sharedId: String?): Int {
        val idx = if (sharedId.isNullOrBlank()) -1 else list.indexOfFirst { it.sharedId == sharedId }
        if (idx < 0) throw PhoneCalendarSourceError.NotFound()
        return idx
    }

    companion object {
        const val DEFAULT_LIST_NATIVE_ID = "conduit_default"
        const val DEFAULT_LIST_TITLE = "Reminders"
        const val DEFAULT_LIST_COLOR = "#E0AA47"
        const val DEFAULT_LIST_SOURCE = "Conduit"

        fun reminderId(nativeId: String): String = PhoneHash.hashed("r_", nativeId)
        fun listSharedId(nativeId: String): String = PhoneHash.hashed("c_", nativeId)
        val defaultListSharedId: String = listSharedId(DEFAULT_LIST_NATIVE_ID)
    }
}
