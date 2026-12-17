package app.conduit.android.phone

import app.conduit.android.data.tr
import kotlinx.serialization.json.JsonObject

/** Errors from reading or mutating calendars or reminders (mirrors iOS `PhoneCalendarSourceError`). */
sealed class PhoneCalendarSourceError(message: String) : Exception(message) {
    class Denied : PhoneCalendarSourceError(tr("Conduit doesn't have access to your calendar. Allow it in Android Settings."))
    class NotFound : PhoneCalendarSourceError(tr("That item isn't on this phone any more."))
    class NoSuchCalendar : PhoneCalendarSourceError(tr("The calendar or list to move it to isn't on this phone any more."))
    class ReadOnly : PhoneCalendarSourceError(tr("That calendar can't be changed."))
    class WriteOnly : PhoneCalendarSourceError(tr("Conduit can only add events, so it can't find existing ones."))
    class LocationAlarm : PhoneCalendarSourceError(tr("Reminders that go off at a place can't be set from Hermes yet."))
}

/** Calendar & reminders source abstraction; a fake stands in for unit tests. */
interface PhoneCalendarSource {
    val eventAccess: PhoneCalendarAccess
    val remindersAuthorized: Boolean

    fun calendars(eventsReadable: Boolean, reminders: Boolean): List<JsonObject>
    suspend fun events(fromMillis: Long, toMillis: Long, hidden: Set<String>, details: Boolean, emails: Boolean, limit: Int): List<JsonObject>
    suspend fun reminders(hidden: Set<String>, details: Boolean, completedSinceMillis: Long, limit: Int): List<JsonObject>
    suspend fun apply(change: PhoneChange, window: LongRange): String?
    suspend fun removeAdded(itemId: String, isEvent: Boolean, window: LongRange)
    fun calendarTitle(id: String?, forEvents: Boolean): String?
    fun nativeCalendarId(forShared: String): String?
    fun startObservingChanges(handler: () -> Unit)
    fun stopObservingChanges()
}

/** Pluggable Android reminders provider so Conduit's local store can be swapped without changing [PhoneSyncEngine]. */
interface PhoneRemindersSource {
    val authorized: Boolean
    fun lists(): List<JsonObject>
    suspend fun reminders(hidden: Set<String>, details: Boolean, completedSinceMillis: Long, limit: Int): List<JsonObject>
    suspend fun apply(change: PhoneChange): String?
    suspend fun removeAdded(itemId: String)
    fun listTitle(id: String?): String?
    fun nativeListId(forShared: String): String?
}
