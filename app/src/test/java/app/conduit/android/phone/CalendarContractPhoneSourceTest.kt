package app.conduit.android.phone

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Instances
import android.provider.CalendarContract.Reminders
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.ZoneOffset

/** One calendar with a daily event of 12 alarms, on [DAYS] days. */
class FakeCalendarProvider : ContentProvider() {
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor {
        val rows: List<Map<String, Any>> = when (uri.pathSegments.first()) {
            "calendars" -> listOf(mapOf(Calendars._ID to 1, Calendars.CALENDAR_DISPLAY_NAME to CALENDAR_TITLE, Calendars.CALENDAR_ACCESS_LEVEL to 700))
            "instances" -> List(DAYS) { day ->
                mapOf(
                    Instances.EVENT_ID to 7, Instances.CALENDAR_ID to 1, Instances.TITLE to "Standup", Instances.RRULE to "FREQ=DAILY",
                    Instances.BEGIN to day * DAY_MS, Instances.END to day * DAY_MS + 60_000L,
                )
            }
            "reminders" -> List(12) { mapOf(Reminders.MINUTES to it) }
            else -> listOf(mapOf(Attendees.ATTENDEE_NAME to "Ana", Attendees.ATTENDEE_EMAIL to "ana@example.org"))
        }
        reads += uri.pathSegments.first()
        return MatrixCursor(projection!!).apply { rows.forEach { row -> addRow(projection.map { row[it] }) } }
    }

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0

    companion object {
        const val DAYS = 180
        const val DAY_MS = 86_400_000L
        val CALENDAR_TITLE = "c".repeat(150)
        val reads = mutableListOf<String>()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CalendarContractPhoneSourceTest {
    private val source by lazy {
        val app = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_CALENDAR)
        Robolectric.setupContentProvider(FakeCalendarProvider::class.java, CalendarContract.AUTHORITY)
        CalendarContractPhoneSource(app, LocalRemindersPhoneSource({ null }, { true }), zone = { ZoneOffset.UTC })
    }

    @Before fun clearReads() = FakeCalendarProvider.reads.clear()

    private fun events() = runBlocking {
        source.events(0, FakeCalendarProvider.DAYS * FakeCalendarProvider.DAY_MS, emptySet(), details = true, emails = true, PhoneSyncLimits.MAX_EVENTS)
    }

    @Test fun `an event brings the ten alarms the host takes and a calendar its whole name`() {
        assertEquals((0..9).toList(), events().first()["alarms_min"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertEquals(FakeCalendarProvider.CALENDAR_TITLE, source.calendars(eventsReadable = true, reminders = false).single()["title"]!!.jsonPrimitive.content)
    }

    @Test fun `a repeating event's alarms and guests are read once, not once a day`() {
        val events = events()
        assertEquals(FakeCalendarProvider.DAYS, events.map { it["id"] }.toSet().size)
        assertEquals(setOf("Ana"), events.map { it["attendees"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content }.toSet())
        assertEquals(listOf("calendars", "instances", "reminders", "attendees"), FakeCalendarProvider.reads)
    }
}
