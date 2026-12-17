package app.conduit.android.phone

import app.conduit.android.location.SharingStorage
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

internal val PhoneStorageJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; coerceInputValues = true }

internal inline fun <reified T> SharingStorage.readObj(key: String): T? =
    get(key)?.let { runCatching { PhoneStorageJson.decodeFromString<T>(it) }.getOrNull() }

internal inline fun <reified T> SharingStorage.writeObj(key: String, value: T) =
    put(key, PhoneStorageJson.encodeToString(value))

internal inline fun <reified T> SharingStorage.writeList(key: String, list: List<T>) {
    if (list.isEmpty()) remove(key) else writeObj(key, list)
}

internal fun newPhoneId(): String = UUID.randomUUID().toString().replace("-", "").lowercase(Locale.ROOT)

@Serializable
enum class PhoneCalendarAccess(val wire: String) {
    FULL("full"), READ_ONLY("read_only"), WRITE_ONLY("write_only"), OFF("off");

    val reads: Boolean get() = this == FULL || this == READ_ONLY
    val adds: Boolean get() = this == FULL || this == WRITE_ONLY
}

@Serializable
enum class PhoneCalendarWindow(val days: Int) {
    DAYS_30(30), DAYS_60(60), DAYS_180(180);

    companion object {
        val DEFAULT = DAYS_60
        const val PAST_DAYS = 7
    }
}

@Serializable
data class PhoneSyncDestination(val dashboardId: String, val profile: String = "default", val host: String = "")

@Serializable
enum class PhoneShortcutTargetType { URI_CALLBACK, APP_URI, BROADCAST_INTENT }

/** Allowlisted Android automation Hermes may ask to run (max 50). Wire sends `{ name, note? }` only. */
@Serializable
data class PhoneShortcut(
    val name: String,
    val note: String? = null,
    val targetType: PhoneShortcutTargetType = PhoneShortcutTargetType.APP_URI,
    val targetValue: String = "",
    val packageName: String? = null,
    val expectsCallback: Boolean = targetType == PhoneShortcutTargetType.URI_CALLBACK,
) {
    val id: String get() = name.lowercase(Locale.ROOT)

    fun toWireJson(): JsonObject = buildJsonObject {
        put("name", name)
        note?.takeIf { it.isNotEmpty() }?.let { put("note", it) }
    }

    companion object {
        const val MAXIMUM = 50
        const val NAME_CHARS = 100
        const val NOTE_CHARS = 200
        const val INPUT_CHARS = 4_000
        private val DISALLOWED_SCHEMES = setOf("conduit", "file", "content", "javascript", "data", "intent")
        private val SCHEME_PREFIX = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):")

        fun hasAllowedUriScheme(template: String): Boolean {
            val trimmed = template.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("{")) return false
            val scheme = SCHEME_PREFIX.find(trimmed)?.groupValues?.get(1)?.lowercase(Locale.ROOT) ?: return false
            return scheme !in DISALLOWED_SCHEMES
        }

        fun create(
            name: String,
            note: String? = null,
            targetType: PhoneShortcutTargetType = PhoneShortcutTargetType.APP_URI,
            targetValue: String = "",
            packageName: String? = null,
            expectsCallback: Boolean = targetType == PhoneShortcutTargetType.URI_CALLBACK,
        ): PhoneShortcut? {
            val cleanName = name.trim().take(NAME_CHARS).takeIf { it.isNotEmpty() } ?: return null
            val cleanTarget = targetValue.trim()
            if (targetType != PhoneShortcutTargetType.BROADCAST_INTENT && cleanTarget.isNotEmpty() && !hasAllowedUriScheme(cleanTarget)) {
                return null
            }
            return PhoneShortcut(
                name = cleanName,
                note = note?.trim()?.take(NOTE_CHARS)?.takeIf { it.isNotEmpty() },
                targetType = targetType,
                targetValue = cleanTarget,
                packageName = packageName?.trim()?.takeIf { it.isNotEmpty() },
                expectsCallback = expectsCallback && targetType == PhoneShortcutTargetType.URI_CALLBACK,
            )
        }
    }
}

@Serializable
data class PhoneSyncPreferences(
    val destination: PhoneSyncDestination? = null,
    val calendar: PhoneCalendarAccess = PhoneCalendarAccess.OFF,
    val reminders: Boolean = false,
    val remindersReadOnly: Boolean = false,
    val details: Boolean = false,
    val attendeeEmails: Boolean = false,
    val status: Boolean = false,
    val focus: Boolean = false,
    val autoAdd: Boolean = false,
    val window: PhoneCalendarWindow = PhoneCalendarWindow.DEFAULT,
    val hiddenCalendars: Set<String> = emptySet(),
    val alarms: Boolean = false,
    val contacts: Boolean = false,
    val contactsEdit: Boolean = false,
    val shortcuts: Boolean = false,
    val shortcutsRunWithoutAsking: Boolean = false,
    val shortcutList: List<PhoneShortcut> = emptyList(),
    val photos: Boolean = false,
    val turnStatus: Boolean = false,
    val otherProfiles: Boolean = false,
    val voiceReaders: List<String> = emptyList(),
) {
    val effectiveContactsEdit: Boolean get() = contacts && contactsEdit
    val effectiveTurnStatus: Boolean get() = (status || focus) && turnStatus
    val effectiveShortcutsAuto: Boolean get() = shortcuts && shortcutsRunWithoutAsking
    val effectiveRemindersReadOnly: Boolean get() = reminders && remindersReadOnly
    val sharesAnything: Boolean
        get() = calendar != PhoneCalendarAccess.OFF || reminders || status || focus || alarms || contacts || shortcuts || photos
    val isOn: Boolean get() = destination != null && sharesAnything
    val takesChanges: Boolean
        get() = calendar.adds || (reminders && !remindersReadOnly) || alarms || shortcuts || effectiveContactsEdit || photos

    fun listedShortcut(named: String): PhoneShortcut? =
        shortcutList.firstOrNull { it.name.equals(named, ignoreCase = true) }

    fun allows(kind: PhoneChange.Kind): Boolean = when {
        kind.isAlarm -> alarms
        kind == PhoneChange.Kind.RUN_SHORTCUT -> shortcuts
        kind.isContact -> effectiveContactsEdit
        kind == PhoneChange.Kind.SEND_PHOTO -> photos
        kind.isEvent -> if (kind.isAddition) calendar.adds else calendar == PhoneCalendarAccess.FULL
        else -> reminders && !remindersReadOnly
    }

    val fingerprint: String
        get() = "${calendar.wire}|$reminders|$details|$attendeeEmails|${window.days}|${hiddenCalendars.sorted().joinToString(",")}"

    /** The `sharing` object every `/phone/ingest` batch carries, matching iOS `PhoneSyncPreferences.sharingJSON`. */
    fun sharingJson(): JsonObject = buildJsonObject {
        put("calendar", if (calendar == PhoneCalendarAccess.READ_ONLY) PhoneCalendarAccess.FULL.wire else calendar.wire)
        put("calendar_read_only", calendar == PhoneCalendarAccess.READ_ONLY)
        put("reminders", reminders)
        put("reminders_read_only", effectiveRemindersReadOnly)
        put("details", details)
        put("attendee_emails", details && attendeeEmails)
        put("status", status)
        put("focus", focus)
        put("auto_add", autoAdd)
        put("alarms", alarms)
        put("contacts", contacts)
        put("shortcuts", shortcuts)
        put("shortcuts_auto", effectiveShortcutsAuto)
        put("contacts_edit", effectiveContactsEdit)
        put("photos", photos)
        put("turn_status", effectiveTurnStatus)
        put("voice_readers", JsonArray(voiceReaders.map(::JsonPrimitive)))
        put("other_profiles", otherProfiles)
        put("past_days", PhoneCalendarWindow.PAST_DAYS)
        put("future_days", window.days)
    }

    companion object {
        const val STORAGE_KEY = "phone.prefs.v1"
    }
}

@Serializable
data class PhoneSyncPendingDeletion(val dashboardId: String, val profile: String, val deviceId: String) {
    companion object {
        const val STORAGE_KEY = "phone.pendingDeletions.v1"
        fun loadAll(storage: SharingStorage): List<PhoneSyncPendingDeletion> = storage.readObj(STORAGE_KEY) ?: emptyList()
        fun owed(storage: SharingStorage, dashboardId: String): PhoneSyncPendingDeletion? = loadAll(storage).firstOrNull { it.dashboardId == dashboardId }
        fun save(storage: SharingStorage, deletion: PhoneSyncPendingDeletion) = storage.writeList(STORAGE_KEY, loadAll(storage).filter { it != deletion } + deletion)
        fun clear(storage: SharingStorage, deletion: PhoneSyncPendingDeletion) = storage.writeList(STORAGE_KEY, loadAll(storage).filter { it != deletion })
    }
}

@Serializable
sealed interface PhoneSyncPause {
    @Serializable @SerialName("sign_in") data object SignInRequired : PhoneSyncPause
    @Serializable @SerialName("plugin_missing") data object PluginMissing : PhoneSyncPause
    @Serializable @SerialName("other_dashboard") data object OtherDashboard : PhoneSyncPause
    @Serializable @SerialName("plugin_off") data class PluginOff(val remedy: String) : PhoneSyncPause
    @Serializable @SerialName("refused") data class Refused(val detail: String) : PhoneSyncPause
}

@Serializable
data class PhoneChangeResult(
    val id: String,
    val outcome: Outcome,
    val itemId: String? = null,
    val note: String? = null,
    val result: String? = null,
) {
    @Serializable
    enum class Outcome(val wire: String) {
        APPLIED("applied"), EDITED("edited"), DISMISSED("dismissed"), FAILED("failed"), EXPIRED("expired")
    }

    fun toWireJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("outcome", outcome.wire)
        itemId?.let { put("item_id", it) }
        note?.let { put("note", it.take(200)) }
        result?.takeIf { it.isNotEmpty() }?.let { put("result", it.take(RESULT_CHARS)) }
    }

    companion object {
        const val RESULT_CHARS = 4_000
        const val RESULTS_BYTES = 16_000

        /** Encodes results for `/phone/exchange` within the 16,000-byte JSON-escaped budget without splitting characters. */
        fun toWireJsonList(results: List<PhoneChangeResult>): JsonArray {
            var budget = RESULTS_BYTES
            return buildJsonArray {
                for (item in results) {
                    val trimmed = item.result?.let { whole ->
                        val out = StringBuilder()
                        var i = 0
                        while (i < whole.length) {
                            val ch = whole[i]
                            if (ch == '\r' && i + 1 < whole.length && whole[i + 1] == '\n') {
                                if (out.length + 2 > RESULT_CHARS || 4 > budget) break
                                out.append("\r\n"); budget -= 4; i += 2; continue
                            }
                            val cp = Character.codePointAt(whole, i)
                            val n = Character.charCount(cp)
                            if (out.length + n > RESULT_CHARS) break
                            val size = when {
                                ch == '\n' || ch == '\t' || ch == '"' || ch == '\\' -> 2
                                cp < 0x20 || cp == 0x7F -> { i += n; continue }
                                else -> whole.substring(i, i + n).toByteArray(Charsets.UTF_8).size
                            }
                            if (size > budget) break
                            out.append(whole, i, i + n); budget -= size; i += n
                        }
                        out.toString().takeIf { it.isNotEmpty() }
                    }
                    add(item.copy(result = trimmed).toWireJson())
                }
            }
        }
    }
}

data class PhoneClockTime(val hour: Int, val minute: Int) {
    val text: String get() = String.format(Locale.US, "%02d:%02d", hour, minute)

    companion object {
        fun parse(text: String): PhoneClockTime? {
            val p = text.split(':')
            if (p.size != 2 || p.any { it.length != 2 }) return null
            val h = p[0].toIntOrNull()?.takeIf { it in 0..23 } ?: return null
            val m = p[1].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
            return PhoneClockTime(h, m)
        }
    }
}

data class PhoneChangeFields(
    val title: String? = null, val startMs: Long? = null, val endMs: Long? = null, val allDay: Boolean? = null,
    val calendarId: String? = null, val location: String? = null, val notes: String? = null, val url: String? = null,
    val alarmsMinutes: List<Int>? = null, val dueMs: Long? = null, val dueAllDay: Boolean? = null, val dueText: String? = null,
    val priority: Int? = null, val listId: String? = null, val completed: Boolean? = null, val label: String? = null,
    val atMs: Long? = null, val time: PhoneClockTime? = null, val repeats: List<String>? = null, val seconds: Int? = null,
    val shortcut: String? = null, val input: String? = null, val contact: PhoneContactEdit? = null,
    val personName: String? = null, val takenMs: Long? = null, val place: String? = null,
) {
    companion object {
        val WEEKDAYS = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")

        fun fromJson(json: JsonObject): PhoneChangeFields {
            val dueText = json.str("due")
            val repeats = json.strList("repeats")?.map { it.lowercase(Locale.ROOT) }
                ?.let { list -> WEEKDAYS.filter { it in list } }?.takeIf { it.isNotEmpty() }
            val safeUrl = json.str("url")?.takeIf {
                val l = it.lowercase(Locale.ROOT); l.startsWith("http://") || l.startsWith("https://")
            }?.take(PhoneSyncLimits.URL_CHARS)
            val alarmsMin = (json["alarms_min"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }?.filter { it in 0..10_080 }
            return PhoneChangeFields(
                title = json.str("title")?.take(200),
                startMs = json.str("start")?.let(PhoneDates::parse),
                endMs = json.str("end")?.let(PhoneDates::parse),
                allDay = json.bool("all_day"),
                calendarId = json.str("calendar_id"),
                location = json.str("location")?.take(300),
                notes = json.str("notes")?.take(PhoneSyncLimits.NOTES_CHARS),
                url = safeUrl,
                alarmsMinutes = alarmsMin,
                dueMs = dueText?.let(PhoneDates::parse),
                dueAllDay = json.bool("due_all_day"),
                dueText = dueText,
                priority = json.int("priority"),
                listId = json.str("list_id"),
                completed = json.bool("completed"),
                label = json.str("label")?.trim()?.take(60)?.takeIf { it.isNotEmpty() },
                atMs = json.str("at")?.let(PhoneDates::parse),
                time = json.str("time")?.let(PhoneClockTime::parse),
                repeats = repeats,
                seconds = json.int("seconds"),
                shortcut = json.str("shortcut")?.trim()?.take(PhoneShortcut.NAME_CHARS)?.takeIf { it.isNotEmpty() },
                input = json.str("input")?.take(PhoneShortcut.INPUT_CHARS)?.takeIf { it.isNotEmpty() },
                contact = PhoneContactEdit.fromJson(json),
                personName = json.str("name")?.take(120)?.takeIf { it.isNotEmpty() },
                takenMs = json.str("taken")?.let(PhoneDates::parse),
                place = json.str("place")?.take(100)?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

data class PhoneChange(
    val id: String,
    val kind: Kind,
    val auto: Boolean = false,
    val reason: String? = null,
    val sessionTitle: String? = null,
    val eventId: String? = null,
    val reminderId: String? = null,
    val alarmId: String? = null,
    val contactId: String? = null,
    val photoId: String? = null,
    val span: String? = null,
    val fields: PhoneChangeFields = PhoneChangeFields(),
    val createdAtMs: Long? = null,
) {
    enum class Kind(val wire: String) {
        ADD_EVENT("add_event"), UPDATE_EVENT("update_event"), DELETE_EVENT("delete_event"),
        ADD_REMINDER("add_reminder"), UPDATE_REMINDER("update_reminder"), COMPLETE_REMINDER("complete_reminder"), DELETE_REMINDER("delete_reminder"),
        SET_ALARM("set_alarm"), SET_TIMER("set_timer"), CANCEL_ALARM("cancel_alarm"),
        RUN_SHORTCUT("run_shortcut"),
        ADD_CONTACT("add_contact"), UPDATE_CONTACT("update_contact"), DELETE_CONTACT("delete_contact"),
        SEND_PHOTO("send_photo");

        val isAddition: Boolean get() = this == ADD_EVENT || this == ADD_REMINDER
        val isEvent: Boolean get() = this == ADD_EVENT || this == UPDATE_EVENT || this == DELETE_EVENT
        val isAlarm: Boolean get() = this == SET_ALARM || this == SET_TIMER || this == CANCEL_ALARM
        val isContact: Boolean get() = this == ADD_CONTACT || this == UPDATE_CONTACT || this == DELETE_CONTACT
        val addsWithoutAsking: Boolean get() = isAddition || this == SET_ALARM || this == SET_TIMER

        companion object {
            fun fromWire(value: String?): Kind? = entries.firstOrNull { it.wire == value }
        }
    }

    companion object {
        fun fromJson(element: JsonElement): PhoneChange? {
            val json = element as? JsonObject ?: return null
            val id = json.str("id")?.takeIf { it.isNotEmpty() && it.length <= 80 } ?: return null
            val kind = Kind.fromWire(json.str("kind")) ?: return null
            val target = json["target"] as? JsonObject
            val fieldsObj = json["fields"] as? JsonObject ?: JsonObject(emptyMap())
            val eventId = target?.str("event_id")
            val reminderId = target?.str("reminder_id")
            val alarmId = target?.str("alarm_id")
            val contactId = target?.str("contact_id")
            val photoId = target?.str("photo_id")
            val fields = PhoneChangeFields.fromJson(fieldsObj)
            val valid = when (kind) {
                Kind.UPDATE_EVENT, Kind.DELETE_EVENT -> eventId != null
                Kind.UPDATE_REMINDER, Kind.COMPLETE_REMINDER, Kind.DELETE_REMINDER -> reminderId != null
                Kind.ADD_EVENT -> fields.title != null && fields.startMs != null
                Kind.ADD_REMINDER -> fields.title != null
                Kind.SET_ALARM -> fields.atMs != null || fields.time != null
                Kind.SET_TIMER -> fields.seconds in 5..86_400
                Kind.CANCEL_ALARM -> alarmId != null
                Kind.RUN_SHORTCUT -> fields.shortcut != null
                Kind.ADD_CONTACT -> fields.contact?.hasName == true
                Kind.UPDATE_CONTACT -> contactId != null && fields.contact != null
                Kind.DELETE_CONTACT -> contactId != null
                Kind.SEND_PHOTO -> photoId != null
            }
            if (!valid) return null
            return PhoneChange(
                id = id, kind = kind, auto = json.bool("auto") ?: false,
                reason = json.str("reason")?.take(200), sessionTitle = json.str("session_title")?.take(80),
                eventId = eventId, reminderId = reminderId, alarmId = alarmId, contactId = contactId, photoId = photoId,
                span = fieldsObj.str("span") ?: target?.str("span"), fields = fields,
                createdAtMs = json.str("created_at")?.let(PhoneDates::parse),
            )
        }
    }
}

@Serializable
data class PhoneFocusSnapshot(val active: Boolean, val label: String? = null, val holdCalls: Boolean = false, val atMs: Long) {
    fun toWireJson(zoneId: ZoneId = ZoneId.systemDefault()): JsonObject = buildJsonObject {
        put("at", PhoneDates.format(atMs, zoneId))
        put("active", active)
        put("hold_calls", holdCalls)
        label?.trim()?.take(MAX_LABEL_CHARS)?.takeIf { it.isNotEmpty() }?.let { put("label", it) }
    }

    companion object {
        const val STORAGE_KEY = "phone.focus.v1"
        const val MAX_LABEL_CHARS = 40
        fun load(storage: SharingStorage): PhoneFocusSnapshot? = storage.readObj(STORAGE_KEY)
        fun save(storage: SharingStorage, snapshot: PhoneFocusSnapshot) = storage.writeObj(STORAGE_KEY, snapshot)
        fun clear(storage: SharingStorage) = storage.remove(STORAGE_KEY)
    }
}

data class PhoneChangePrompt(
    val change: PhoneChange,
    val calendarTitle: String? = null,
    val alarmTitle: String? = null,
    val personName: String? = null,
) {
    val id: String get() = change.id
}

data class PhoneAutoAdded(
    val changeId: String,
    val itemId: String,
    val title: String,
    val calendarTitle: String? = null,
    val isEvent: Boolean = false,
    val isAlarm: Boolean = false,
) {
    val id: String get() = changeId
}

enum class PhoneSyncReason {
    CONNECTED, FOREGROUND, MESSAGE_SENT, CALENDAR_CHANGED, FOCUS_CHANGED, BACKGROUND_REFRESH, PUSH, ANSWERED, MANUAL, TURNED_ON, VOICE_CALL
}

object PhoneDates {
    private val isoOffset = DateTimeFormatter.ISO_OFFSET_DATE_TIME
    private val isoDay = DateTimeFormatter.ISO_LOCAL_DATE

    fun format(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(epochMs).atZone(zoneId).withNano(0).format(isoOffset)

    fun parse(text: String, zoneId: ZoneId = ZoneId.systemDefault()): Long? {
        val t = text.trim()
        runCatching { OffsetDateTime.parse(t).toInstant().toEpochMilli() }.getOrNull()?.let { return it }
        runCatching { Instant.parse(t).toEpochMilli() }.getOrNull()?.let { return it }
        return if (t.length == 10) runCatching { LocalDate.parse(t, isoDay).atStartOfDay(zoneId).toInstant().toEpochMilli() }.getOrNull() else null
    }
}

object PhoneSyncLimits {
    const val MAX_EVENTS = 4_000
    const val MAX_REMINDERS = 1_000
    const val NOTES_CHARS = 2_000
    const val URL_CHARS = 1_000
    const val COMPLETED_REMINDER_DAYS = 14
    const val FULL_SYNC_INTERVAL_MS = 24L * 3600L * 1000L
    const val STATUS_REFRESH_MS = 15L * 60L * 1000L
    const val BATCH_ITEMS = 5_000
    const val BATCH_BYTES = 3_000_000
}

/** Pluggable calendar & reminders provider; Calendar & Reminders sync implements this cleanly. */
interface PhoneCalendarSource {
    val eventAccess: PhoneCalendarAccess get() = PhoneCalendarAccess.OFF
    val remindersAuthorized: Boolean get() = false
    fun calendars(eventsReadable: Boolean, reminders: Boolean): List<JsonObject> = emptyList()
    suspend fun events(fromMs: Long, toMs: Long, hidden: Set<String>, details: Boolean, emails: Boolean, limit: Int): List<JsonObject> = emptyList()
    suspend fun reminders(hidden: Set<String>, details: Boolean, completedSinceMs: Long, limit: Int): List<JsonObject> = emptyList()
    fun calendarTitle(id: String?, forEvents: Boolean): String? = null
    suspend fun apply(change: PhoneChange, fromMs: Long, toMs: Long): String? = throw UnsupportedOperationException("Calendar sync is not configured.")
    suspend fun removeAdded(itemId: String, isEvent: Boolean) {}

    object Empty : PhoneCalendarSource
}

interface PhoneAlarmSource {
    val isSupported: Boolean
    val authorized: Boolean
    fun alarms(nowMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): List<JsonObject>?
    suspend fun apply(change: PhoneChange, nowMs: Long): String
    fun cancel(id: String)
}

interface PhoneStatusSource {
    suspend fun snapshot(nowMs: Long): JsonObject
}

interface PhoneContactsSource {
    val access: PhoneContactsAccess
    suspend fun read(identifiers: List<String>): Map<String, PhoneContactRead>
    suspend fun identifiers(forIds: Set<String>): Map<String, String>?
    suspend fun applyChange(change: PhoneChange, contactId: String?): String
}

interface PhoneShortcutRunning {
    val canRun: Boolean
    suspend fun run(shortcut: PhoneShortcut, input: String?): String?
}

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
internal fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
internal fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
internal fun JsonObject.strList(key: String): List<String>? = (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
