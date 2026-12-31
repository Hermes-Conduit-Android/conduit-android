package app.conduit.android.launch

import android.app.Activity
import android.content.OperationApplicationException
import android.net.Uri
import android.os.RemoteException
import app.conduit.android.data.tr
import app.conduit.android.phone.AndroidContactsPhoneSource
import app.conduit.android.phone.CalendarContractPhoneSource
import app.conduit.android.phone.LocalRemindersPhoneSource
import app.conduit.android.phone.PhoneCalendarSourceError
import app.conduit.android.phone.PhoneChange
import app.conduit.android.phone.PhoneChangeFields
import app.conduit.android.phone.PhoneContactChangeError
import app.conduit.android.phone.PhoneContactEdit
import app.conduit.android.phone.PhoneDates
import app.conduit.android.phone.PhonePerson
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.json.JSONArray
import org.json.JSONObject

/**
 * The user's contacts and calendar for one open mini app, from
 * `hermes.device.contacts`, `contactsPick`, `contactsWrite`, `contactsDelete`,
 * `calendar`, `calendarWrite` and `calendarDelete`. It goes through Conduit's
 * own [AndroidContactsPhoneSource] and [CalendarContractPhoneSource], so the
 * same rules apply as in Settings: a contact is changed by lookup key, a
 * repeating event needs `span`, and Android decides which calendars may be
 * written.
 */
internal class MiniAppPersonal(private val activity: Activity) {
    private val contacts = AndroidContactsPhoneSource(activity)
    private val calendar by lazy {
        // CalendarContractPhoneSource also reads reminder lists; a mini app never touches those.
        CalendarContractPhoneSource(activity, LocalRemindersPhoneSource({ null }, { false }))
    }

    /** Checked before changing anything, and again just before it is written; the viewer refuses after a revoke or when the app is left. */
    var guard: () -> Unit = {}

    suspend fun contacts(): JSONObject = JSONObject().put("items", JSONArray(contacts.all(MAX_CONTACTS).map(::person)))

    /** The one contact the user picked in Android's picker, or null when it can't be read. */
    suspend fun picked(uri: Uri): JSONObject? {
        guard()
        return contacts.readPickedContactUri(uri)?.let(::person)
    }

    /** Adds a contact, or changes the one [id] names with the fields given, as `action` says. */
    suspend fun contactWrite(options: JSONObject): JSONObject {
        guard()
        val edit = edit(options) ?: throw refusal(tr("Give the contact a name, or something to change."))
        val id = options.optString("id").takeIf { it.isNotEmpty() }
        val action = options.optString("action").ifEmpty { if (id == null) ADD else UPDATE }
        return when (action) {
            ADD -> {
                if (!edit.hasName) throw refusal(tr("Give the contact a name."))
                val change = PhoneChange(changeId(), PhoneChange.Kind.ADD_CONTACT, fields = PhoneChangeFields(contact = edit))
                JSONObject().put("id", handle(applyContact(change, null)))
            }
            UPDATE -> {
                if (id == null) throw refusal(tr("Which contact?"))
                val key = keyFor(id)
                guard()
                val change = PhoneChange(changeId(), PhoneChange.Kind.UPDATE_CONTACT, contactId = key, fields = PhoneChangeFields(contact = edit))
                JSONObject().put("id", handle(applyContact(change, key)))
            }
            else -> throw refusal(tr("Say whether to add or change it."))
        }
    }

    suspend fun contactDelete(options: JSONObject): JSONObject {
        guard()
        val id = options.optString("id")
        if (id.isEmpty()) throw refusal(tr("Which contact?"))
        val key = keyFor(id)
        guard()
        val change = PhoneChange(changeId(), PhoneChange.Kind.DELETE_CONTACT, contactId = key)
        applyContact(change, key)
        return JSONObject().put("id", id)
    }

    suspend fun calendar(options: JSONObject): JSONObject {
        val from = PhoneDates.parse(options.optString("from")) ?: System.currentTimeMillis()
        val to = PhoneDates.parse(options.optString("to")) ?: (from + DEFAULT_SPAN_MS)
        if (to <= from) throw refusal(tr("The end has to come after the start."))
        if (to - from > MAX_SPAN_MS) throw refusal(tr("Ask for up to a year at a time."))
        val events = calendar.events(from, to, emptySet(), details = true, emails = false, limit = MAX_EVENTS)
        return JSONObject()
            .put("calendars", JSONArray(calendar.calendars(eventsReadable = true, reminders = false).map(::json)))
            .put("events", JSONArray(events.map(::json)))
    }

    /** Adds an event, or changes the one [PhoneChange.eventId] names; `start` finds a repeating event's occurrence. */
    suspend fun calendarWrite(options: JSONObject): JSONObject {
        guard()
        val fields = PhoneChangeFields.fromJson(body(options))
        val id = options.optString("id").takeIf { it.isNotEmpty() }
        return when (action(options)) {
            ADD -> {
                if (fields.title == null || fields.startMillis == null) throw refusal(tr("Give the event a title and a start."))
                val change = PhoneChange(changeId(), PhoneChange.Kind.ADD_EVENT, fields = fields)
                guard()
                JSONObject().put("id", applyCalendar(change, 0L..0L) ?: JSONObject.NULL)
            }
            UPDATE -> {
                val at = occurrence(options, id)
                guard()
                val change = PhoneChange(changeId(), PhoneChange.Kind.UPDATE_EVENT, eventId = id, span = span(options), fields = fields)
                JSONObject().put("id", applyCalendar(change, at) ?: JSONObject.NULL)
            }
            else -> throw refusal(tr("Say whether to add or change it."))
        }
    }

    suspend fun calendarDelete(options: JSONObject): JSONObject {
        guard()
        val id = options.optString("id")
        val at = occurrence(options, id)
        guard()
        val change = PhoneChange(changeId(), PhoneChange.Kind.DELETE_EVENT, eventId = id, span = span(options))
        applyCalendar(change, at)
        return JSONObject().put("id", id)
    }

    /**
     * The occurrence a change or delete is about: [MiniAppEvent.start] from
     * [calendar], which the page has; for a change to another time it comes as
     * `at`, since `start` is then the new time.
     */
    private fun occurrence(options: JSONObject, id: String?): LongRange {
        if (id.isNullOrEmpty()) throw refusal(tr("Which event?"))
        val at = options.optString("at").ifEmpty { options.optString("start") }
        val start = PhoneDates.parse(at) ?: throw refusal(tr("Which event?"))
        return start..start
    }

    private fun action(options: JSONObject) = options.optString("action").ifEmpty { ADD }

    private fun span(options: JSONObject) = options.optString("span").takeIf { it == "this" || it == "future" }

    private suspend fun applyContact(change: PhoneChange, contactId: String?): String = try {
        contacts.applyChange(change, contactId)
    } catch (e: PhoneContactChangeError) {
        throw refusal(e.message.orEmpty())
    } catch (e: OperationApplicationException) {
        throw refusal(tr("Your contacts app refused that change."))
    } catch (e: RemoteException) {
        throw refusal(tr("Your contacts app refused that change."))
    }

    private suspend fun applyCalendar(change: PhoneChange, window: LongRange): String? = try {
        calendar.apply(change, window)
    } catch (e: PhoneCalendarSourceError) {
        throw refusal(e.message.orEmpty())
    } catch (e: OperationApplicationException) {
        throw refusal(tr("Your calendar refused that change."))
    } catch (e: RemoteException) {
        throw refusal(tr("Your calendar refused that change."))
    }

    /** The lookup key of the contact behind a handle the page was given. */
    private suspend fun keyFor(handle: String): String =
        contacts.identifiers(setOf(handle))?.get(handle) ?: throw refusal(tr("That contact isn't on this phone any more."))

    private fun edit(options: JSONObject): PhoneContactEdit? = PhoneContactEdit.fromJson(body(options))

    private fun body(options: JSONObject): JsonObject =
        runCatching { Json.parseToJsonElement(options.toString()) }.getOrNull() as? JsonObject ?: JsonObject(emptyMap())

    private fun changeId(): String = UUID.randomUUID().toString()

    /** The page's own handle for a contact: the hash Conduit uses elsewhere, never the phone's lookup key. */
    private fun handle(identifier: String?): String = identifier?.let(PhonePerson::idForContact).orEmpty()

    private fun person(p: PhonePerson): JSONObject = JSONObject()
        .put("id", p.id)
        .put("name", p.name)
        .also { out ->
            p.nickname?.let { out.put("nickname", it) }
            p.organization?.let { out.put("organization", it) }
            p.birthday?.let { out.put("birthday", it) }
        }
        .put("phones", JSONArray(p.phones.map { JSONObject().put("number", it.number).put("label", it.label ?: JSONObject.NULL) }))
        .put("emails", JSONArray(p.emails.map { JSONObject().put("address", it.address).put("label", it.label ?: JSONObject.NULL) }))

    private fun json(value: JsonObject): JSONObject = JSONObject(value.toString())

    private fun refusal(text: String) = MiniAppRefusal(text)

    companion object {
        private const val ADD = "add"
        private const val UPDATE = "update"
        private const val MAX_CONTACTS = 500
        private const val MAX_EVENTS = 300
        private const val DEFAULT_SPAN_MS = 30L * 24 * 60 * 60 * 1000
        private const val MAX_SPAN_MS = 366L * 24 * 60 * 60 * 1000
    }
}

/** A refusal the page reads as its Error's message. */
internal class MiniAppRefusal(message: String) : Exception(message)
