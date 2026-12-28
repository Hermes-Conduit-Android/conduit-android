package app.conduit.android.phone

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import android.provider.CalendarContract.Reminders
import androidx.core.content.ContextCompat
import app.conduit.android.location.string
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.max

/**
 * Android `CalendarContract` implementation of [PhoneCalendarSource], delegating
 * reminders to [remindersSource]. Mirrors iOS `EventKitPhoneSource`: hashed IDs
 * (`c_`, `e_`, `r_`), `Instances` recurrence expansion, UTC midnight `ALL_DAY = 1`
 * math, and `this`/`future` span support.
 */
class CalendarContractPhoneSource(
    private val context: Context,
    val remindersSource: PhoneRemindersSource,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) : PhoneCalendarSource {

    private val observerLock = Any()
    private var observer: ContentObserver? = null

    /**
     * Android `CalendarContract` cannot resolve a `CALENDAR_ID` without `READ_CALENDAR`,
     * so without `READ_CALENDAR` event access is [PhoneCalendarAccess.OFF] (write-only
     * mode is enforced in software by [PhoneSyncPreferences.calendar]).
     */
    override val eventAccess: PhoneCalendarAccess
        get() = when {
            hasPermission(Manifest.permission.READ_CALENDAR) && hasPermission(Manifest.permission.WRITE_CALENDAR) ->
                PhoneCalendarAccess.FULL
            hasPermission(Manifest.permission.READ_CALENDAR) -> PhoneCalendarAccess.READ_ONLY
            else -> PhoneCalendarAccess.OFF
        }

    override val remindersAuthorized: Boolean get() = remindersSource.authorized

    private fun hasPermission(perm: String): Boolean =
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED

    private data class NativeCalendar(
        val id: Long, val title: String, val color: Int, val accountName: String,
        val writable: Boolean, val isPrimary: Boolean,
    ) {
        val idString: String get() = id.toString()
        val sharedId: String get() = calendarId(idString)
    }

    private data class NativeInstance(
        val eventId: Long, val calendarId: Long, val beginMillis: Long, val endMillis: Long,
        val title: String, val allDay: Boolean, val eventTimeZone: String?, val availability: Int,
        val status: Int, val rrule: String?, val rdate: String?, val organizer: String?,
        val ownerAccount: String?, val selfAttendeeStatus: Int, val location: String?,
        val description: String?, val dtStartMillis: Long,
    ) {
        val sharedId: String get() = eventId(eventId.toString(), beginMillis)
        val recurring: Boolean get() = !rrule.isNullOrBlank() || !rdate.isNullOrBlank()
    }

    private fun <T> queryRows(
        uri: Uri, projection: Array<String>, selection: String? = null,
        args: Array<String>? = null, limit: Int = Int.MAX_VALUE, read: (Cursor) -> T?,
    ): List<T> {
        val out = mutableListOf<T>()
        runCatching {
            context.contentResolver.query(uri, projection, selection, args, null)?.use { c ->
                while (c.moveToNext() && out.size < limit) read(c)?.let(out::add)
            }
        }
        return out
    }

    private fun queryCalendars(): List<NativeCalendar> {
        if (!hasPermission(Manifest.permission.READ_CALENDAR)) return emptyList()
        val proj = arrayOf(
            Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.CALENDAR_COLOR,
            Calendars.ACCOUNT_NAME, Calendars.CALENDAR_ACCESS_LEVEL, Calendars.IS_PRIMARY,
        )
        return queryRows(Calendars.CONTENT_URI, proj, "${Calendars.VISIBLE} = 1") { c ->
            NativeCalendar(
                id = c.getLong(0), title = c.getString(1).orEmpty(), color = c.getInt(2),
                accountName = c.getString(3).orEmpty(),
                writable = c.getInt(4) >= Calendars.CAL_ACCESS_CONTRIBUTOR,
                isPrimary = c.getInt(5) == 1,
            )
        }
    }

    private fun defaultWritableCalendar(cals: List<NativeCalendar>): NativeCalendar? =
        cals.firstOrNull { it.isPrimary && it.writable } ?: cals.firstOrNull { it.writable }

    override fun calendars(eventsReadable: Boolean, reminders: Boolean): List<JsonObject> {
        val out = mutableListOf<JsonObject>()
        if (eventsReadable && hasPermission(Manifest.permission.READ_CALENDAR)) {
            val native = queryCalendars().take(100)
            val defaultId = defaultWritableCalendar(native)?.id ?: native.firstOrNull()?.id
            native.mapTo(out) { cal ->
                buildJsonObject {
                    put("id", cal.sharedId); put("title", cal.title.take(200)); put("kind", "event")
                    put("color", formatColorHex(cal.color)); put("source", cal.accountName.take(60))
                    put("writable", cal.writable); put("shared", false); put("default", cal.id == defaultId)
                }
            }
        }
        if (reminders && remindersAuthorized) {
            out += remindersSource.lists().take((100 - out.size).coerceAtLeast(0))
        }
        return out
    }

    /** Single-pass background calendar & reminder-list query for Settings UI (avoids N+1 `nativeCalendarId` queries). */
    suspend fun calendarRows(): List<PhoneCalendarRow> = withContext(Dispatchers.IO) {
        val out = mutableListOf<PhoneCalendarRow>()
        if (eventAccess.reads && hasPermission(Manifest.permission.READ_CALENDAR)) {
            queryCalendars().take(100).mapTo(out) { cal ->
                PhoneCalendarRow(cal.sharedId, cal.title.take(200), cal.idString, isReminder = false)
            }
        }
        if (remindersAuthorized) {
            remindersSource.lists().take((100 - out.size).coerceAtLeast(0)).mapNotNullTo(out) { e ->
                val id = e.string("id") ?: return@mapNotNullTo null
                PhoneCalendarRow(id, e.string("title").orEmpty(), remindersSource.nativeListId(id), isReminder = true)
            }
        }
        out
    }

    override suspend fun events(
        fromMillis: Long, toMillis: Long, hidden: Set<String>, details: Boolean, emails: Boolean, limit: Int,
    ): List<JsonObject> = withContext(Dispatchers.IO) {
        if (!hasPermission(Manifest.permission.READ_CALENDAR)) return@withContext emptyList()
        val visible = queryCalendars().filter { it.idString !in hidden }.map { it.id }.toSet()
        if (visible.isEmpty()) return@withContext emptyList()
        val localZone = zone()
        // A repeating event is one instance per day it falls on, all with the same alarms and guests.
        val alarms = HashMap<Long, List<Int>>()
        val attendees = HashMap<Long, List<JsonObject>>()
        queryInstances(fromMillis, toMillis)
            .filter { it.calendarId in visible }
            .sortedBy { it.beginMillis }
            .take(limit)
            .map { inst ->
                instanceToWireJson(
                    inst, alarms.getOrPut(inst.eventId) { queryAlarms(inst.eventId) },
                    if (details) attendees.getOrPut(inst.eventId) { queryAttendees(inst.eventId, emails) } else emptyList(),
                    details, localZone,
                )
            }
    }

    override suspend fun reminders(
        hidden: Set<String>, details: Boolean, completedSinceMillis: Long, limit: Int,
    ): List<JsonObject> = remindersSource.reminders(hidden, details, completedSinceMillis, limit)

    private fun queryInstances(fromMillis: Long, toMillis: Long): List<NativeInstance> {
        if (!hasPermission(Manifest.permission.READ_CALENDAR)) return emptyList()
        val proj = arrayOf(
            Instances.EVENT_ID, Instances.CALENDAR_ID, Instances.BEGIN, Instances.END, Instances.TITLE,
            Instances.ALL_DAY, Instances.EVENT_TIMEZONE, Instances.AVAILABILITY, Instances.STATUS,
            Instances.RRULE, Instances.RDATE, Instances.ORGANIZER, Instances.OWNER_ACCOUNT,
            Instances.SELF_ATTENDEE_STATUS, Instances.EVENT_LOCATION, Instances.DESCRIPTION, Instances.DTSTART,
        )
        val uri = Instances.CONTENT_URI.buildUpon().apply {
            ContentUris.appendId(this, fromMillis); ContentUris.appendId(this, toMillis)
        }.build()
        return queryRows(uri, proj) { c ->
            val status = c.getInt(8)
            if (status == Events.STATUS_CANCELED) return@queryRows null
            NativeInstance(
                eventId = c.getLong(0), calendarId = c.getLong(1), beginMillis = c.getLong(2), endMillis = c.getLong(3),
                title = c.getString(4).orEmpty(), allDay = c.getInt(5) == 1, eventTimeZone = c.getString(6),
                availability = c.getInt(7), status = status, rrule = c.getString(9), rdate = c.getString(10),
                organizer = c.getString(11), ownerAccount = c.getString(12), selfAttendeeStatus = c.getInt(13),
                location = c.getString(14), description = c.getString(15), dtStartMillis = c.getLong(16),
            )
        }
    }

    /** Up to the 10 alarms an event may have on the host (phone_store's MAX_ALARMS), which leaves out one with more. */
    private fun queryAlarms(eventId: Long): List<Int> =
        queryRows(Reminders.CONTENT_URI, arrayOf(Reminders.MINUTES), "${Reminders.EVENT_ID} = ?", arrayOf(eventId.toString()), 10) {
            it.getInt(0).takeIf { m -> m >= 0 }
        }

    private fun queryAttendees(eventId: Long, emails: Boolean): List<JsonObject> = queryRows(
        Attendees.CONTENT_URI,
        arrayOf(Attendees.ATTENDEE_NAME, Attendees.ATTENDEE_EMAIL, Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_TYPE, Attendees.ATTENDEE_RELATIONSHIP),
        "${Attendees.EVENT_ID} = ?", arrayOf(eventId.toString()), 30,
    ) { c ->
        buildJsonObject {
            put("name", c.getString(0).orEmpty().take(120))
            put("status", mapAttendeeStatus(c.getInt(2)))
            put("role", mapAttendeeRole(c.getInt(3), c.getInt(4)))
            if (emails) c.getString(1)?.takeIf { it.isNotBlank() }?.let { put("email", it.take(254)) }
        }
    }

    private fun instanceToWireJson(
        inst: NativeInstance, alarms: List<Int>, attendees: List<JsonObject>, details: Boolean, localZone: ZoneId,
    ): JsonObject {
        val eventZone = if (inst.allDay) localZone else inst.eventTimeZone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: localZone
        val (wireStart, wireEnd) = if (inst.allDay) {
            val sDate = inst.beginMillis.toLocalDate(ZoneOffset.UTC)
            val eDate = inst.endMillis.toLocalDate(ZoneOffset.UTC).let { if (it.isAfter(sDate)) it else sDate.plusDays(1) }
            PhoneDates.format(sDate.atStartOfDay(localZone).toInstant().toEpochMilli(), localZone) to
                PhoneDates.format(eDate.atStartOfDay(localZone).toInstant().toEpochMilli(), localZone)
        } else {
            PhoneDates.format(inst.beginMillis, eventZone) to PhoneDates.format(inst.endMillis, eventZone)
        }
        return buildJsonObject {
            put("id", inst.sharedId); put("calendar_id", calendarId(inst.calendarId.toString()))
            put("title", inst.title.take(200)); put("start", wireStart); put("end", wireEnd)
            put("all_day", inst.allDay); put("time_zone", eventZone.id)
            put("availability", mapAvailability(inst.availability)); put("status", mapStatus(inst.status))
            put("recurring", inst.recurring)
            put("organizer_is_me", inst.organizer.isNullOrBlank() || inst.organizer.equals(inst.ownerAccount, ignoreCase = true))
            put("my_status", mapAttendeeStatus(inst.selfAttendeeStatus))
            inst.location?.takeIf { it.isNotEmpty() }?.let { put("location", it.take(300)) }
            if (alarms.isNotEmpty()) put("alarms_min", JsonArray(alarms.map(::JsonPrimitive)))
            if (details) {
                inst.description?.takeIf { it.isNotEmpty() }?.let { put("notes", it.take(PhoneSyncLimits.NOTES_CHARS)) }
                if (attendees.isNotEmpty()) put("attendees", JsonArray(attendees))
            }
        }
    }

    override suspend fun apply(change: PhoneChange, window: LongRange): String? = withContext(Dispatchers.IO) {
        if (change.kind.isReminder) return@withContext remindersSource.apply(change)
        val fields = change.fields
        when (change.kind) {
            PhoneChange.Kind.ADD_EVENT -> {
                if (!hasPermission(Manifest.permission.READ_CALENDAR) || !hasPermission(Manifest.permission.WRITE_CALENDAR)) {
                    throw PhoneCalendarSourceError.Denied()
                }
                val cals = queryCalendars()
                val target = fields.calendarId?.let { id -> cals.firstOrNull { it.sharedId == id } }
                    ?: defaultWritableCalendar(cals) ?: throw PhoneCalendarSourceError.NotFound()
                if (!target.writable) throw PhoneCalendarSourceError.ReadOnly()
                val values = buildEventValues(fields, target.id, existing = null)
                val newId = insertEvent(values, fields.alarmsMinutes)
                if (eventAccess == PhoneCalendarAccess.FULL) eventId(newId.toString(), values.getAsLong(Events.DTSTART) ?: 0L) else null
            }
            PhoneChange.Kind.UPDATE_EVENT -> {
                val (inst, cals) = findWritableInstance(change.eventId.orEmpty(), window)
                val targetCalId = moveDestination(fields.calendarId, { id -> cals.firstOrNull { it.sharedId == id } }, { it.writable })?.id ?: inst.calendarId
                val values = buildEventValues(fields, targetCalId, existing = inst)
                val id = when {
                    inst.recurring && change.span != "future" ->
                        insertEvent(values.withExceptionKeys(inst), fields.alarmsMinutes)
                    inst.recurring -> updateRecurringFuture(inst, values, fields.alarmsMinutes)
                    else -> {
                        context.contentResolver.update(ContentUris.withAppendedId(Events.CONTENT_URI, inst.eventId), values, null, null)
                        fields.alarmsMinutes?.let { writeAlarms(inst.eventId, it) }
                        inst.eventId
                    }
                }
                eventId(id.toString(), values.getAsLong(Events.DTSTART) ?: inst.beginMillis)
            }
            PhoneChange.Kind.DELETE_EVENT -> {
                val (inst, _) = findWritableInstance(change.eventId.orEmpty(), window)
                deleteInstance(inst, change.span)
                inst.sharedId
            }
            else -> throw PhoneCalendarSourceError.NotFound()
        }
    }

    override suspend fun removeAdded(itemId: String, isEvent: Boolean, window: LongRange) = withContext(Dispatchers.IO) {
        if (!isEvent) { remindersSource.removeAdded(itemId); return@withContext }
        val inst = findInstance(itemId, window)
        context.contentResolver.delete(ContentUris.withAppendedId(Events.CONTENT_URI, inst.eventId), null, null)
        Unit
    }

    override fun calendarTitle(id: String?, forEvents: Boolean): String? {
        if (!forEvents) return remindersSource.listTitle(id)
        val cals = queryCalendars()
        return id?.let { wanted -> cals.firstOrNull { it.sharedId == wanted }?.title }
            ?: defaultWritableCalendar(cals)?.title ?: cals.firstOrNull()?.title
    }

    override fun nativeCalendarId(forShared: String): String? =
        queryCalendars().firstOrNull { it.sharedId == forShared }?.idString ?: remindersSource.nativeListId(forShared)

    override fun startObservingChanges(handler: () -> Unit) {
        synchronized(observerLock) {
            if (observer != null || !hasPermission(Manifest.permission.READ_CALENDAR)) return
            val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) = handler()
                override fun onChange(selfChange: Boolean, uri: Uri?) = handler()
            }
            runCatching { context.contentResolver.registerContentObserver(Events.CONTENT_URI, true, obs); observer = obs }
        }
    }

    override fun stopObservingChanges() {
        val obs = synchronized(observerLock) { observer.also { observer = null } } ?: return
        runCatching { context.contentResolver.unregisterContentObserver(obs) }
    }

    private fun findInstance(sharedId: String, window: LongRange): NativeInstance {
        when (eventAccess) {
            PhoneCalendarAccess.FULL -> Unit
            PhoneCalendarAccess.WRITE_ONLY -> throw PhoneCalendarSourceError.WriteOnly()
            PhoneCalendarAccess.READ_ONLY, PhoneCalendarAccess.OFF -> throw PhoneCalendarSourceError.Denied()
        }
        val pad = 30L * 86_400_000L
        return queryInstances(window.first - pad, window.last + pad).firstOrNull { it.sharedId == sharedId }
            ?: throw PhoneCalendarSourceError.NotFound()
    }

    /**
     * Updates a recurring series from [inst] onward (`span == "future"`): Android requires
     * `DURATION` with null `DTEND` on recurring rows, and mid-series edits truncate the old
     * master's `RRULE` and insert a new recurring series so past occurrences stay intact.
     */
    private fun updateRecurringFuture(inst: NativeInstance, values: ContentValues, alarms: List<Int>?): Long {
        val start = values.getAsLong(Events.DTSTART) ?: inst.beginMillis
        val end = values.getAsLong(Events.DTEND) ?: inst.endMillis
        val allDay = values.getAsInteger(Events.ALL_DAY) == 1
        values.putNull(Events.DTEND)
        values.put(Events.DURATION, rfc5545Duration(start, end, allDay))
        val uri = ContentUris.withAppendedId(Events.CONTENT_URI, inst.eventId)
        if (inst.beginMillis <= inst.dtStartMillis || inst.rrule.isNullOrBlank()) {
            context.contentResolver.update(uri, values, null, null)
            alarms?.let { writeAlarms(inst.eventId, it) }
            return inst.eventId
        }
        context.contentResolver.update(
            uri,
            ContentValues().apply { put(Events.RRULE, rruleUntilBefore(inst.rrule, inst.beginMillis)) },
            null,
            null,
        )
        values.put(Events.RRULE, rruleWithoutCount(inst.rrule))
        return insertEvent(values, alarms)
    }

    private fun findWritableInstance(sharedId: String, window: LongRange): Pair<NativeInstance, List<NativeCalendar>> {
        val inst = findInstance(sharedId, window)
        val cals = queryCalendars()
        if (cals.firstOrNull { it.id == inst.calendarId }?.writable != true) throw PhoneCalendarSourceError.ReadOnly()
        return inst to cals
    }

    private fun insertEvent(values: ContentValues, alarms: List<Int>?): Long {
        val uri = context.contentResolver.insert(Events.CONTENT_URI, values) ?: throw PhoneCalendarSourceError.NotFound()
        return ContentUris.parseId(uri).also { id -> alarms?.let { writeAlarms(id, it) } }
    }

    private fun ContentValues.withExceptionKeys(inst: NativeInstance) = apply {
        put(Events.ORIGINAL_ID, inst.eventId)
        put(Events.ORIGINAL_INSTANCE_TIME, inst.beginMillis)
        put(Events.ORIGINAL_ALL_DAY, if (inst.allDay) 1 else 0)
    }

    private fun deleteInstance(inst: NativeInstance, span: String?) {
        val resolver = context.contentResolver
        val uri = ContentUris.withAppendedId(Events.CONTENT_URI, inst.eventId)
        when {
            !inst.recurring || (span == "future" && (inst.beginMillis <= inst.dtStartMillis || inst.rrule.isNullOrBlank())) ->
                resolver.delete(uri, null, null)
            span == "future" ->
                resolver.update(uri, ContentValues().apply { put(Events.RRULE, rruleUntilBefore(inst.rrule!!, inst.beginMillis)) }, null, null)
            else -> resolver.insert(
                Events.CONTENT_URI,
                ContentValues().withExceptionKeys(inst).apply {
                    put(Events.CALENDAR_ID, inst.calendarId); put(Events.DTSTART, inst.beginMillis)
                    put(Events.DTEND, inst.endMillis); put(Events.TITLE, inst.title)
                    put(Events.ALL_DAY, if (inst.allDay) 1 else 0)
                    put(Events.EVENT_TIMEZONE, if (inst.allDay) "UTC" else (inst.eventTimeZone ?: zone().id))
                    put(Events.STATUS, Events.STATUS_CANCELED)
                },
            )
        }
    }

    private fun buildEventValues(fields: PhoneChangeFields, calendarId: Long, existing: NativeInstance?): ContentValues {
        val localZone = zone()
        val allDay = fields.allDay ?: existing?.allDay ?: false
        return ContentValues().apply {
            put(Events.CALENDAR_ID, calendarId)
            (fields.title ?: existing?.title)?.let { put(Events.TITLE, it) }
            put(Events.ALL_DAY, if (allDay) 1 else 0)
            if (allDay) {
                val existingZone = if (existing?.allDay == true) ZoneOffset.UTC else localZone
                val prevDays = existing?.let {
                    max(1L, it.endMillis.toLocalDate(existingZone).toEpochDay() - it.beginMillis.toLocalDate(existingZone).toEpochDay())
                } ?: 1L
                val startDate = fields.startText?.let { PhoneDates.parseLocalDate(it, localZone) }
                    ?: fields.startMillis?.toLocalDate(localZone)
                    ?: existing?.beginMillis?.toLocalDate(existingZone) ?: LocalDate.now(localZone)
                val endDate = fields.endText?.let { PhoneDates.parseLocalDate(it, localZone) } ?: fields.endMillis?.toLocalDate(localZone)
                val (utcStart, utcEnd) = allDayUtcBounds(startDate, endDate, prevDays)
                put(Events.DTSTART, utcStart); put(Events.DTEND, utcEnd); put(Events.EVENT_TIMEZONE, "UTC")
            } else {
                val prevDuration = existing?.let { max(0L, it.endMillis - it.beginMillis) } ?: 3_600_000L
                val start = fields.startMillis ?: existing?.beginMillis ?: System.currentTimeMillis()
                val tz = if (existing?.allDay == false) existing.eventTimeZone ?: localZone.id else localZone.id
                put(Events.DTSTART, start); put(Events.DTEND, max(start, fields.endMillis ?: (start + prevDuration)))
                put(Events.EVENT_TIMEZONE, tz)
            }
            (fields.location ?: existing?.location)?.let { put(Events.EVENT_LOCATION, it) }
            mergeNotesAndUrl(fields.notes ?: existing?.description, fields.url)?.let { put(Events.DESCRIPTION, it) }
        }
    }

    private fun writeAlarms(eventId: Long, minutes: List<Int>) {
        context.contentResolver.delete(Reminders.CONTENT_URI, "${Reminders.EVENT_ID} = ?", arrayOf(eventId.toString()))
        minutes.take(3).forEach { min ->
            context.contentResolver.insert(
                Reminders.CONTENT_URI,
                ContentValues().apply {
                    put(Reminders.EVENT_ID, eventId); put(Reminders.MINUTES, min); put(Reminders.METHOD, Reminders.METHOD_ALERT)
                },
            )
        }
    }

    private fun Long.toLocalDate(z: ZoneId): LocalDate = Instant.ofEpochMilli(this).atZone(z).toLocalDate()

    companion object {
        private val UNTIL_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.US).withZone(ZoneOffset.UTC)

        fun calendarId(nativeId: String): String = PhoneHash.hashed("c_", nativeId)
        fun eventId(nativeEventId: String, occurrenceStartMillis: Long): String =
            PhoneHash.hashed("e_", nativeEventId, (occurrenceStartMillis / 1000L).toString())
        fun formatColorHex(color: Int): String = String.format(Locale.US, "#%06X", color and 0xFFFFFF)

        /** DST-safe UTC midnight `[DTSTART, DTEND)` bounds required by Android `CalendarContract` for `ALL_DAY = 1`. */
        fun allDayUtcBounds(startDate: LocalDate, endDate: LocalDate?, defaultDays: Long = 1L): Pair<Long, Long> {
            val resolvedEnd = if (endDate != null && endDate.isAfter(startDate)) endDate else startDate.plusDays(max(1L, defaultDays))
            return startDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() to
                resolvedEnd.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        }

        /** Rewrites RFC 5545 `RRULE` to terminate 1 second before [occurrenceStartMillis], stripping `UNTIL`/`COUNT`. */
        fun rruleUntilBefore(rrule: String, occurrenceStartMillis: Long): String {
            val parts = rrule.split(';').filter {
                it.isNotBlank() && !it.startsWith("UNTIL=", ignoreCase = true) && !it.startsWith("COUNT=", ignoreCase = true)
            }
            val until = UNTIL_FORMATTER.format(Instant.ofEpochMilli((occurrenceStartMillis - 1000L).coerceAtLeast(0L)))
            return (parts + "UNTIL=$until").joinToString(";")
        }

        /** Strips `COUNT=` when splitting a recurring series so the new series does not over-repeat. */
        fun rruleWithoutCount(rrule: String): String =
            rrule.split(';').filter { it.isNotBlank() && !it.startsWith("COUNT=", ignoreCase = true) }.joinToString(";")

        /** RFC 5545 `DURATION` required by Android `CalendarContract` on recurring event rows (`DTEND = null`). */
        fun rfc5545Duration(startMillis: Long, endMillis: Long, allDay: Boolean): String = if (allDay) {
            val s = Instant.ofEpochMilli(startMillis).atZone(ZoneOffset.UTC).toLocalDate()
            val e = Instant.ofEpochMilli(endMillis).atZone(ZoneOffset.UTC).toLocalDate()
            "P${max(1L, e.toEpochDay() - s.toEpochDay())}D"
        } else {
            "PT${max(0L, (endMillis - startMillis) / 1000L)}S"
        }

        fun <T> moveDestination(id: String?, find: (String) -> T?, isWritable: (T) -> Boolean): T? {
            if (id == null) return null
            val found = find(id) ?: throw PhoneCalendarSourceError.NoSuchCalendar()
            if (!isWritable(found)) throw PhoneCalendarSourceError.ReadOnly()
            return found
        }

        fun mergeNotesAndUrl(notes: String?, url: String?): String? = when {
            url.isNullOrBlank() -> notes
            notes.isNullOrBlank() -> url
            notes.contains(url) -> notes
            else -> "$notes\n\n$url"
        }

        private fun mapAvailability(v: Int) = when (v) {
            Events.AVAILABILITY_BUSY -> "busy"; Events.AVAILABILITY_FREE -> "free"
            Events.AVAILABILITY_TENTATIVE -> "tentative"; else -> "none"
        }

        private fun mapStatus(v: Int) = when (v) {
            Events.STATUS_CONFIRMED -> "confirmed"; Events.STATUS_TENTATIVE -> "tentative"
            Events.STATUS_CANCELED -> "canceled"; else -> "none"
        }

        private fun mapAttendeeStatus(v: Int) = when (v) {
            Attendees.ATTENDEE_STATUS_ACCEPTED -> "accepted"; Attendees.ATTENDEE_STATUS_DECLINED -> "declined"
            Attendees.ATTENDEE_STATUS_TENTATIVE -> "tentative"; Attendees.ATTENDEE_STATUS_INVITED -> "pending"
            else -> "none"
        }

        private fun mapAttendeeRole(type: Int, rel: Int) = when {
            rel == Attendees.RELATIONSHIP_ORGANIZER -> "chair"
            type == Attendees.TYPE_REQUIRED -> "required"
            type == Attendees.TYPE_OPTIONAL -> "optional"
            else -> "unknown"
        }
    }
}
