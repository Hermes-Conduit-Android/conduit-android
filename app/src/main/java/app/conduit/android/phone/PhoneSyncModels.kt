package app.conduit.android.phone

import app.conduit.android.location.LocationBinding
import app.conduit.android.location.LocationTime
import app.conduit.android.location.SharingStorage
import app.conduit.android.location.bool
import app.conduit.android.location.int
import app.conduit.android.location.string
import app.conduit.android.push.NotificationE2E
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Models, wire serialization, date helpers, and limits for `conduit-phone-v1` (iOS `PhoneSyncModels.swift`). */

typealias PhoneSyncDestination = LocationBinding

internal val phoneStoreJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

internal inline fun <reified T> SharingStorage.readObj(key: String): T? =
    get(key)?.let { runCatching { phoneStoreJson.decodeFromString<T>(it) }.getOrNull() }

internal inline fun <reified T> SharingStorage.writeObj(key: String, value: T) =
    put(key, phoneStoreJson.encodeToString(value))

internal inline fun <reified T> SharingStorage.writeList(key: String, items: List<T>) =
    if (items.isEmpty()) remove(key) else put(key, phoneStoreJson.encodeToString(items))

@Serializable
private data class BindingSurrogate(val dashboardId: String, val profile: String, val host: String)

internal object LocationBindingSerializer : KSerializer<LocationBinding> {
    override val descriptor: SerialDescriptor = BindingSurrogate.serializer().descriptor
    override fun serialize(encoder: Encoder, value: LocationBinding) =
        encoder.encodeSerializableValue(BindingSurrogate.serializer(), BindingSurrogate(value.dashboardId, value.profile, value.host))
    override fun deserialize(decoder: Decoder): LocationBinding =
        decoder.decodeSerializableValue(BindingSurrogate.serializer()).let { LocationBinding(it.dashboardId, it.profile, it.host) }
}

@Serializable
enum class PhoneCalendarAccess(val wire: String) {
    FULL("full"), READ_ONLY("read_only"), WRITE_ONLY("write_only"), OFF("off");

    val reads: Boolean get() = this == FULL || this == READ_ONLY
    val adds: Boolean get() = this == FULL || this == WRITE_ONLY

    companion object {
        fun fromWire(value: String?): PhoneCalendarAccess? = entries.firstOrNull { it.wire == value }
    }
}

@Serializable
enum class PhoneCalendarWindow(val days: Int) {
    DAYS_30(30), DAYS_60(60), DAYS_180(180);

    companion object {
        val DEFAULT: PhoneCalendarWindow = DAYS_60
        const val PAST_DAYS = 7
        fun fromDays(days: Int?): PhoneCalendarWindow? = entries.firstOrNull { it.days == days }
    }
}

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
    @Serializable(with = LocationBindingSerializer::class)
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
    val shortcutsAuto: Boolean = false,
    val shortcutList: List<PhoneShortcut> = emptyList(),
    val photos: Boolean = false,
    val turnStatus: Boolean = false,
    val voiceReaders: List<String> = emptyList(),
    val otherProfiles: Boolean = false,
) {
    val effectiveContactsEdit: Boolean get() = contacts && contactsEdit
    val effectiveShortcutsAuto: Boolean get() = shortcuts && shortcutsAuto
    val effectiveTurnStatus: Boolean get() = (status || focus) && turnStatus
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
        get() = listOf(calendar.wire, reminders, details, attendeeEmails, window.days, hiddenCalendars.sorted().joinToString(","))
            .joinToString("|")

    /** Wire `sharing` object carried on `/phone/ingest`; read-only sends `calendar: "full"` + `calendar_read_only: true`. */
    fun sharingJson(): JsonObject = buildJsonObject {
        put("calendar", if (calendar == PhoneCalendarAccess.READ_ONLY) PhoneCalendarAccess.FULL.wire else calendar.wire)
        put("calendar_read_only", calendar == PhoneCalendarAccess.READ_ONLY)
        put("reminders", reminders)
        put("reminders_read_only", reminders && remindersReadOnly)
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

    fun toJson(): JsonObject = phoneStoreJson.encodeToJsonElement(this).jsonObject

    companion object {
        fun fromJson(value: JsonElement?): PhoneSyncPreferences =
            value?.let { runCatching { phoneStoreJson.decodeFromJsonElement<PhoneSyncPreferences>(it) }.getOrNull() }
                ?: PhoneSyncPreferences()
    }
}

@Serializable
data class PhoneSyncPendingDeletion(val dashboardId: String, val profile: String, val deviceId: String) {
    fun toJson(): JsonObject = phoneStoreJson.encodeToJsonElement(this).jsonObject

    companion object {
        fun fromJson(el: JsonElement?): PhoneSyncPendingDeletion? =
            el?.let { runCatching { phoneStoreJson.decodeFromJsonElement<PhoneSyncPendingDeletion>(it) }.getOrNull() }
    }
}

@Serializable
sealed interface PhoneSyncPause {
    @Serializable @SerialName("sign_in_required") data object SignInRequired : PhoneSyncPause
    @Serializable @SerialName("plugin_missing") data object PluginMissing : PhoneSyncPause
    @Serializable @SerialName("other_dashboard") data object OtherDashboard : PhoneSyncPause
    @Serializable @SerialName("plugin_off") data class PluginOff(val remedy: String) : PhoneSyncPause
    @Serializable @SerialName("refused") data class Refused(val detail: String) : PhoneSyncPause

    fun toJson(): JsonObject = phoneStoreJson.encodeToJsonElement<PhoneSyncPause>(this).jsonObject

    companion object {
        fun fromJson(el: JsonElement?): PhoneSyncPause? =
            el?.let { runCatching { phoneStoreJson.decodeFromJsonElement<PhoneSyncPause>(it) }.getOrNull() }
    }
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
        APPLIED("applied"), EDITED("edited"), DISMISSED("dismissed"), FAILED("failed"), EXPIRED("expired");
        companion object {
            fun fromWire(value: String?): Outcome? = entries.firstOrNull { it.wire == value }
        }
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

        fun toWireJsonArray(results: List<PhoneChangeResult>): JsonArray {
            var budget = RESULTS_BYTES
            return buildJsonArray {
                for (item in results) {
                    val trimmed = item.result?.let { whole ->
                        buildString {
                            val limited = whole.take(RESULT_CHARS)
                            var i = 0
                            while (i < limited.length) {
                                val cp = Character.codePointAt(limited, i)
                                val count = Character.charCount(cp)
                                i += count
                                if (cp == '\r'.code || cp == 0x7F || (cp < 0x20 && cp != '\n'.code && cp != '\t'.code)) continue
                                val piece = if (count == 1) cp.toChar().toString() else String(Character.toChars(cp))
                                val size = if (count == 1 && cp.toChar() in "\n\t\"\\") 2 else piece.toByteArray().size
                                if (size > budget) break
                                append(piece); budget -= size
                            }
                        }.ifEmpty { null }
                    }
                    add(item.copy(result = trimmed).toWireJson())
                }
            }
        }
    }
}

@Serializable
data class PhoneClockTime(val hour: Int, val minute: Int) {
    val text: String get() = "%02d:%02d".format(Locale.US, hour, minute)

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
    val createdAtMillis: Long? = null,
) {
    @Serializable
    enum class Kind(val wire: String) {
        ADD_EVENT("add_event"), UPDATE_EVENT("update_event"), DELETE_EVENT("delete_event"),
        ADD_REMINDER("add_reminder"), UPDATE_REMINDER("update_reminder"),
        COMPLETE_REMINDER("complete_reminder"), DELETE_REMINDER("delete_reminder"),
        SET_ALARM("set_alarm"), SET_TIMER("set_timer"), CANCEL_ALARM("cancel_alarm"),
        RUN_SHORTCUT("run_shortcut"),
        ADD_CONTACT("add_contact"), UPDATE_CONTACT("update_contact"), DELETE_CONTACT("delete_contact"),
        SEND_PHOTO("send_photo");

        val isAddition: Boolean get() = this == ADD_EVENT || this == ADD_REMINDER
        val isEvent: Boolean get() = wire.endsWith("_event")
        val isReminder: Boolean get() = wire.endsWith("_reminder")
        val isAlarm: Boolean get() = this == SET_ALARM || this == SET_TIMER || this == CANCEL_ALARM
        val isContact: Boolean get() = wire.endsWith("_contact")
        val addsWithoutAsking: Boolean get() = isAddition || this == SET_ALARM || this == SET_TIMER

        companion object {
            fun fromWire(value: String?): Kind? = entries.firstOrNull { it.wire == value }
        }
    }

    companion object {
        fun fromJson(obj: JsonObject): PhoneChange? {
            val id = obj.string("id")?.takeIf { it.isNotEmpty() && it.length <= 80 } ?: return null
            val kind = Kind.fromWire(obj.string("kind")) ?: return null
            val target = obj["target"] as? JsonObject
            val fieldsObj = obj["fields"] as? JsonObject ?: JsonObject(emptyMap())
            val fields = PhoneChangeFields.fromJson(fieldsObj)
            val eventId = target?.string("event_id")
            val reminderId = target?.string("reminder_id")
            val alarmId = target?.string("alarm_id")
            val contactId = target?.string("contact_id")
            val photoId = target?.string("photo_id")
            val valid = when (kind) {
                Kind.UPDATE_EVENT, Kind.DELETE_EVENT -> eventId != null
                Kind.UPDATE_REMINDER, Kind.COMPLETE_REMINDER, Kind.DELETE_REMINDER -> reminderId != null
                Kind.ADD_EVENT -> fields.title != null && fields.startMillis != null
                Kind.ADD_REMINDER -> fields.title != null
                Kind.SET_ALARM -> fields.atMillis != null || fields.time != null
                Kind.SET_TIMER -> fields.seconds in 5..86_400
                Kind.CANCEL_ALARM -> alarmId != null
                Kind.RUN_SHORTCUT -> fields.shortcut != null
                Kind.ADD_CONTACT -> fields.hasContactName
                Kind.UPDATE_CONTACT -> contactId != null && fields.hasContactFields
                Kind.DELETE_CONTACT -> contactId != null
                Kind.SEND_PHOTO -> photoId != null
            }
            if (!valid) return null
            return PhoneChange(
                id = id, kind = kind, auto = obj.bool("auto") ?: false,
                reason = obj.string("reason")?.take(200), sessionTitle = obj.string("session_title")?.take(80),
                eventId = eventId, reminderId = reminderId, alarmId = alarmId, contactId = contactId, photoId = photoId,
                span = fieldsObj.string("span") ?: target?.string("span"),
                fields = fields, createdAtMillis = obj.string("created_at")?.let { PhoneDates.parse(it) },
            )
        }
    }
}

data class PhoneChangeFields(
    val title: String? = null, val startMillis: Long? = null, val endMillis: Long? = null,
    val startText: String? = null, val endText: String? = null, val allDay: Boolean? = null,
    val calendarId: String? = null, val location: String? = null, val notes: String? = null,
    val url: String? = null, val alarmsMinutes: List<Int>? = null, val dueMillis: Long? = null,
    val dueAllDay: Boolean? = null, val dueText: String? = null, val priority: Int? = null,
    val listId: String? = null, val completed: Boolean? = null, val locationAlarmName: String? = null,
    val label: String? = null, val atMillis: Long? = null, val time: PhoneClockTime? = null,
    val repeats: List<String>? = null, val seconds: Int? = null, val shortcut: String? = null,
    val input: String? = null, val personName: String? = null, val contact: PhoneContactEdit? = null,
    val takenMillis: Long? = null, val place: String? = null, val raw: JsonObject = JsonObject(emptyMap()),
) {
    val hasContactName: Boolean
        get() = contact?.hasName == true || listOf("given_name", "family_name", "organization", "name").any { !raw.string(it).isNullOrBlank() }
    val hasContactFields: Boolean
        get() = contact?.hasAnyField == true || hasContactName || listOf("nickname", "relation", "phones", "emails", "birthday").any { it in raw }

    companion object {
        val WEEKDAYS = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")

        fun fromJson(obj: JsonObject): PhoneChangeFields {
            fun nonEmpty(k: String, max: Int, trim: Boolean = false) =
                obj.string(k)?.let { if (trim) it.trim() else it }?.take(max)?.takeIf { it.isNotEmpty() }
            val startText = obj.string("start")
            val endText = obj.string("end")
            val dueText = obj.string("due")
            val url = obj.string("url")?.takeIf {
                it.length <= PhoneSyncLimits.URL_CHARS &&
                    runCatching { URI(it).scheme?.lowercase() in setOf("http", "https") }.getOrDefault(false)
            }
            val alarms = (obj["alarms_min"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }?.filter { it in 0..10_080 }
            val repeats = (obj["repeats"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.lowercase() }
                ?.let { days -> WEEKDAYS.filter { it in days } }?.takeIf { it.isNotEmpty() }
            return PhoneChangeFields(
                title = obj.string("title")?.take(200),
                startMillis = startText?.let(PhoneDates::parse), endMillis = endText?.let(PhoneDates::parse),
                startText = startText, endText = endText, allDay = obj.bool("all_day"),
                calendarId = obj.string("calendar_id"), location = obj.string("location")?.take(300),
                notes = obj.string("notes")?.take(PhoneSyncLimits.NOTES_CHARS), url = url, alarmsMinutes = alarms,
                dueMillis = dueText?.let(PhoneDates::parse), dueAllDay = obj.bool("due_all_day"), dueText = dueText,
                priority = obj.int("priority"), listId = obj.string("list_id"), completed = obj.bool("completed"),
                locationAlarmName = (obj["location_alarm"] as? JsonObject)?.string("name"),
                label = nonEmpty("label", 60, trim = true), atMillis = obj.string("at")?.let(PhoneDates::parse),
                time = obj.string("time")?.let(PhoneClockTime::parse), repeats = repeats, seconds = obj.int("seconds"),
                shortcut = nonEmpty("shortcut", 100, trim = true), input = nonEmpty("input", 4_000),
                personName = nonEmpty("name", 120), contact = PhoneContactEdit.fromJson(obj),
                takenMillis = obj.string("taken")?.let(PhoneDates::parse),
                place = nonEmpty("place", 100), raw = obj,
            )
        }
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
    val isEvent: Boolean,
    val isAlarm: Boolean = false,
    val isTimer: Boolean = false,
) {
    val id: String get() = changeId
    val canUndo: Boolean get() = !isTimer && itemId.isNotEmpty()
}

data class PhoneChangeFailure(val id: String, val message: String)

object PhoneSyncLimits {
    const val MAX_EVENTS = 4_000
    const val MAX_REMINDERS = 1_000
    const val NOTES_CHARS = 2_000
    const val URL_CHARS = 1_000
    const val COMPLETED_REMINDER_DAYS = 14
    const val FULL_SYNC_INTERVAL_MS = 24L * 3_600_000L
    const val STATUS_REFRESH_MS = 15L * 60_000L
    const val BATCH_ITEMS = 5_000
    const val BATCH_BYTES = 3_000_000
    const val CARD_APPROVAL_WINDOW_MS = 15L * 60_000L
    const val KEEPALIVE_MS = 3L * 3_600_000L

    /** The newest photos described for Hermes (phone_store MAX_PHOTOS). */
    const val MAX_PHOTOS = 5_000

    /** Photos described in one go, so a pass stays short; the rest follow on later ones. */
    const val PHOTOS_PER_PASS = 60
    const val PHOTO_PASS_MS = 20_000L

    /** A picture the user said yes to, as a JPEG (phone_store MAX_PHOTO_FILE_BYTES is 1,500,000). */
    const val PHOTO_FILE_BYTES = 1_400_000
}

object PhoneDates {
    private val dayFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    fun format(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String = LocationTime.format(epochMillis, zone)

    fun day(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate().format(dayFormatter)

    fun parse(text: String, defaultZone: ZoneId = ZoneId.systemDefault()): Long? {
        val s = text.trim()
        if (s.isEmpty()) return null
        runCatching { OffsetDateTime.parse(s).toInstant().toEpochMilli() }.getOrNull()?.let { return it }
        if (s.length == 10) {
            return runCatching { LocalDate.parse(s, dayFormatter).atStartOfDay(defaultZone).toInstant().toEpochMilli() }.getOrNull()
        }
        return null
    }

    fun parseLocalDate(text: String, defaultZone: ZoneId = ZoneId.systemDefault()): LocalDate? {
        val s = text.trim()
        if (s.length == 10) return runCatching { LocalDate.parse(s, dayFormatter) }.getOrNull()
        return parse(s, defaultZone)?.let { Instant.ofEpochMilli(it).atZone(defaultZone).toLocalDate() }
    }
}

object PhoneHash {
    private fun sha256(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())

    fun hashed(prefix: String, vararg parts: String): String =
        prefix + NotificationE2E.base64Url(sha256(parts.joinToString("\u001f"))).take(22)

    fun canonicalJson(element: JsonElement): String = when (element) {
        is JsonNull -> "null"
        is JsonPrimitive -> element.toString()
        is JsonArray -> element.joinToString(",", "[", "]", transform = ::canonicalJson)
        is JsonObject -> element.entries.sortedBy { it.key }
            .joinToString(",", "{", "}") { (k, v) -> "${JsonPrimitive(k)}:${canonicalJson(v)}" }
    }

    fun sha256Hex(element: JsonElement): String = sha256(canonicalJson(element)).joinToString("") { "%02x".format(it) }
}

/** Shared Focus/DND snapshot carried on `/phone/ingest` (`focus`). */
@Serializable
data class PhoneFocusSnapshot(
    val active: Boolean,
    val label: String? = null,
    val holdCalls: Boolean = false,
    val atMillis: Long = System.currentTimeMillis(),
) {
    fun toWireJson(zone: ZoneId = ZoneId.systemDefault()): JsonObject = buildJsonObject {
        put("at", PhoneDates.format(atMillis, zone))
        put("active", active)
        put("hold_calls", holdCalls)
        label?.trim()?.take(MAX_LABEL_CHARS)?.takeIf { it.isNotEmpty() }?.let { put("label", it) }
    }

    companion object {
        const val MAX_LABEL_CHARS = 40
        const val STORAGE_KEY = "phone.focus.v1"

        fun load(storage: SharingStorage): PhoneFocusSnapshot? = storage.readObj(STORAGE_KEY)
        fun save(storage: SharingStorage, snapshot: PhoneFocusSnapshot) = storage.writeObj(STORAGE_KEY, snapshot)
        fun clear(storage: SharingStorage) = storage.remove(STORAGE_KEY)
    }
}

interface PhoneStatusSource {
    suspend fun snapshot(nowMillis: Long): JsonObject?
    companion object {
        val Empty = object : PhoneStatusSource {
            override suspend fun snapshot(nowMillis: Long): JsonObject? = null
        }
    }
}

data class PhoneAlarmApplyResult(val itemId: String? = null, val note: String? = null)

interface PhoneAlarmSource {
    val isSupported: Boolean
    val authorized: Boolean
    val canLaunchSystemTimer: Boolean get() = true
    fun alarms(nowMillis: Long, zone: ZoneId): List<JsonObject>?
    suspend fun apply(change: PhoneChange, nowMillis: Long): PhoneAlarmApplyResult
    fun cancel(id: String)
    fun title(id: String): String? = null
    companion object {
        val Empty = object : PhoneAlarmSource {
            override val isSupported: Boolean = false
            override val authorized: Boolean = false
            override val canLaunchSystemTimer: Boolean = false
            override fun alarms(nowMillis: Long, zone: ZoneId): List<JsonObject>? = null
            override suspend fun apply(change: PhoneChange, nowMillis: Long): PhoneAlarmApplyResult = throw PhoneAlarmError.Denied()
            override fun cancel(id: String) {}
        }
    }
}

interface PhoneContactsSource {
    val access: PhoneContactsAccess
    suspend fun read(identifiers: List<String>): Map<String, PhoneContactRead>
    suspend fun identifiers(forIds: Set<String>): Map<String, String>?
    suspend fun applyChange(change: PhoneChange, contactId: String?): String
    companion object {
        val Empty = object : PhoneContactsSource {
            override val access: PhoneContactsAccess = PhoneContactsAccess.DENIED
            override suspend fun read(identifiers: List<String>): Map<String, PhoneContactRead> = emptyMap()
            override suspend fun identifiers(forIds: Set<String>): Map<String, String>? = null
            override suspend fun applyChange(change: PhoneChange, contactId: String?): String = throw PhoneContactChangeError.NoAccess()
        }
    }
}

interface PhoneShortcutRunning {
    val canRun: Boolean
    suspend fun run(shortcut: PhoneShortcut, input: String?): String?
    companion object {
        val Empty = object : PhoneShortcutRunning {
            override val canRun: Boolean = false
            override suspend fun run(shortcut: PhoneShortcut, input: String?): String? = throw PhoneShortcutError.CouldNotOpen()
        }
    }
}
