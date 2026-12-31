package app.conduit.android.launch

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import android.provider.CalendarContract.Reminders
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds
import android.provider.ContactsContract.RawContacts
import app.conduit.android.ConduitApp
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore
import java.io.File
import java.time.Duration
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivity
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

/** A handful of contacts, stored the way `ContactsContract` presents them. */
class FakeContactsProvider : ContentProvider() {
    private var nextContact = 1L
    private var nextData = 1L
    private val data = linkedMapOf<Long, MutableList<MutableMap<String, Any?>>>()

    fun add(name: String, phone: String? = null, email: String? = null): Long {
        val id = nextContact++
        val rows = mutableListOf<MutableMap<String, Any?>>()
        rows += row(id, CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE, name, name.substringBefore(' ', name), name.substringAfter(' ', ""))
        phone?.let { rows += row(id, CommonDataKinds.Phone.CONTENT_ITEM_TYPE, it, CommonDataKinds.Phone.TYPE_MOBILE.toString(), null) }
        email?.let { rows += row(id, CommonDataKinds.Email.CONTENT_ITEM_TYPE, it, CommonDataKinds.Email.TYPE_HOME.toString(), null) }
        data[id] = rows
        return id
    }

    fun count(): Int = data.size

    fun nameOf(id: Long): String? = data[id]?.firstOrNull { it["mimetype"] == CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE }?.get("data1") as? String

    private fun row(contact: Long, mime: String, data1: String?, data2: String?, data3: String?) =
        mutableMapOf<String, Any?>(
            "_id" to nextData++, "raw_contact_id" to contact, "mimetype" to mime,
            "data1" to data1, "data2" to data2, "data3" to data3,
        )

    private fun header(id: Long): Map<String, Any?> =
        mapOf(ContactsContract.Contacts._ID to id, ContactsContract.Contacts.LOOKUP_KEY to "key$id", ContactsContract.Contacts.DISPLAY_NAME_PRIMARY to nameOf(id))

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor {
        val columns = projection ?: arrayOf()
        val path = uri.pathSegments
        val rows: List<Map<String, Any?>> = when {
            path[0] == "contacts" && path.size == 1 -> data.keys.map(::header)
            path[0] == "contacts" && path[1] == "lookup" -> data.keys.filter { "key$it" == Uri.decode(path[2]) }.map(::header)
            path[0] == "contacts" && path.size == 2 -> data.keys.filter { it == path[1].toLongOrNull() }.map(::header)
            path[0] == "contacts" && path.getOrNull(2) == "data" -> data[path[1].toLong()].orEmpty()
            path[0] == "raw_contacts" -> {
                val wanted = args?.firstOrNull()?.toLongOrNull()
                if (wanted != null && data.containsKey(wanted)) listOf(mapOf(RawContacts._ID to wanted, RawContacts.CONTACT_ID to wanted)) else emptyList()
            }
            path[0] == "data" -> {
                val contact = args?.firstOrNull()?.toLongOrNull()
                val mime = args?.getOrNull(1)
                data[contact].orEmpty().filter { mime == null || it["mimetype"] == mime }
            }
            else -> emptyList()
        }
        return MatrixCursor(columns).apply { rows.forEach { r -> addRow(columns.map { r[it] }) } }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri {
        values ?: throw IllegalArgumentException("no values")
        return when (uri.pathSegments[0]) {
            "raw_contacts" -> {
                val id = nextContact++
                data[id] = mutableListOf()
                ContentUris.withAppendedId(RawContacts.CONTENT_URI, id)
            }
            "data" -> {
                val contact = values.getAsLong(ContactsContract.Data.RAW_CONTACT_ID)
                val row = row(contact, values.getAsString(ContactsContract.Data.MIMETYPE).orEmpty(), null, null, null)
                for (key in listOf("data1", "data2", "data3")) if (values.containsKey(key)) row[key] = values.getAsString(key)
                data.getOrPut(contact) { mutableListOf() } += row
                ContentUris.withAppendedId(ContactsContract.Data.CONTENT_URI, row["_id"] as Long)
            }
            else -> throw IllegalArgumentException("unexpected insert $uri")
        }
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int {
        val id = args?.firstOrNull()?.toLongOrNull() ?: return 0
        val row = data.values.flatten().firstOrNull { it["_id"] == id } ?: return 0
        for (key in listOf("data1", "data2", "data3")) if (values?.containsKey(key) == true) row[key] = values.getAsString(key)
        return 1
    }

    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int {
        val target = args?.firstOrNull()?.toLongOrNull() ?: return 0
        return when (uri.pathSegments[0]) {
            "raw_contacts" -> if (data.remove(target) != null) 1 else 0
            "data" -> {
                val mime = args?.getOrNull(1)
                val rows = data[target] ?: return 0
                val before = rows.size
                rows.removeAll { mime == null || it["mimetype"] == mime }
                before - rows.size
            }
            else -> 0
        }
    }

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
}

/** One writable calendar whose events are stored in memory. */
class FakeCalendarProvider : ContentProvider() {
    private var nextEvent = 100L
    val events = linkedMapOf<Long, MutableMap<String, Any?>>()

    fun seed(title: String, start: Long, end: Long): Long {
        val id = nextEvent++
        events[id] = mutableMapOf(
            Events._ID to id, Events.CALENDAR_ID to 1L, Events.TITLE to title, Events.DTSTART to start, Events.DTEND to end,
            Events.ALL_DAY to 0, Events.EVENT_TIMEZONE to "UTC", Events.STATUS to Events.STATUS_CONFIRMED,
            Events.AVAILABILITY to Events.AVAILABILITY_BUSY, Events.EVENT_LOCATION to "home", Events.DESCRIPTION to "notes",
        )
        return id
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor {
        val columns = projection ?: arrayOf()
        val path = uri.pathSegments
        val rows: List<Map<String, Any?>> = when (path[0]) {
            "calendars" -> listOf(
                mapOf(
                    Calendars._ID to 1L, Calendars.CALENDAR_DISPLAY_NAME to "Family", Calendars.CALENDAR_COLOR to 0xFF0000,
                    Calendars.ACCOUNT_NAME to "me@example.org", Calendars.CALENDAR_ACCESS_LEVEL to Calendars.CAL_ACCESS_OWNER,
                    Calendars.IS_PRIMARY to 1,
                ),
            )
            "instances" -> events.values.map { e ->
                e + mapOf(
                    Instances.EVENT_ID to e[Events._ID], Instances.CALENDAR_ID to e[Events.CALENDAR_ID],
                    Instances.BEGIN to e[Events.DTSTART], Instances.END to e[Events.DTEND],
                    Instances.RRULE to e[Events.RRULE], Instances.RDATE to e[Events.RDATE],
                    Instances.ORGANIZER to null, Instances.OWNER_ACCOUNT to "me@example.org",
                    Instances.SELF_ATTENDEE_STATUS to 0,
                )
            }
            "reminders" -> listOf(mapOf(Reminders.MINUTES to 10))
            else -> emptyList()
        }
        return MatrixCursor(columns).apply { rows.forEach { r -> addRow(columns.map { r[it] }) } }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        values ?: return null
        return when (uri.pathSegments[0]) {
            "events" -> {
                val id = nextEvent++
                val row = mutableMapOf<String, Any?>(Events._ID to id)
                for (key in values.keySet()) row[key] = values.get(key)
                if (row[Events.CALENDAR_ID] == null) row[Events.CALENDAR_ID] = 1L
                events[id] = row
                ContentUris.withAppendedId(Events.CONTENT_URI, id)
            }
            "reminders" -> ContentUris.withAppendedId(Reminders.CONTENT_URI, values.getAsLong(Reminders.EVENT_ID))
            else -> null
        }
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int {
        val id = uri.lastPathSegment?.toLongOrNull() ?: return 0
        val row = events[id] ?: return 0
        for (key in values?.keySet().orEmpty()) row[key] = values?.get(key)
        return 1
    }

    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = when (uri.pathSegments[0]) {
        "events" -> if (events.remove(uri.lastPathSegment?.toLongOrNull()) != null) 1 else 0
        "reminders" -> if (args?.firstOrNull()?.toLongOrNull()?.let { events.containsKey(it) } == true) 1 else 0
        else -> 0
    }

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppPersonalTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }
    private lateinit var contacts: FakeContactsProvider
    private lateinit var calendar: FakeCalendarProvider

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
        replies.clear()
        contacts = Robolectric.setupContentProvider(FakeContactsProvider::class.java, ContactsContract.AUTHORITY)
        calendar = Robolectric.setupContentProvider(FakeCalendarProvider::class.java, CalendarContract.AUTHORITY)
    }

    @After
    fun clear() {
        ShadowDialog.reset()
    }

    private fun runningApp(): MiniAppActivity {
        MiniAppStore.createOrUpdate(context, spec, "dash", "ada")!!
        val controller = Robolectric.buildActivity(MiniAppActivity::class.java, MiniAppActivity.intent(context, "timer"))
        val conduit = ConduitApp()
        ReflectionHelpers.setField(conduit, "credentialStore", InMemoryCredentialStore())
        ReflectionHelpers.setField(conduit, "dashboardRegistry", DashboardRegistry(InMemoryRegistryStorage()))
        ReflectionHelpers.callInstanceMethod<Unit>(
            ContextWrapper::class.java, conduit, "attachBaseContext", ReflectionHelpers.ClassParameter.from(Context::class.java, context),
        )
        ReflectionHelpers.setField(Activity::class.java, controller.get(), "mApplication", conduit)
        return controller.create().start().resume().get()
    }

    private fun MiniAppActivity.page(message: String, app: MiniAppRecord = saved, from: String? = null, top: Boolean = true) =
        receive(app, message, Uri.parse(from ?: MiniAppParse.origin(app.id, app.instance)), top) { replies += it }

    private fun waitUntil(done: () -> Boolean) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(10)
        }
        throw AssertionError("nothing happened in 5 s")
    }

    private fun questionInFront(inFront: Boolean) {
        val focus = ReflectionHelpers.ClassParameter.from(Boolean::class.java, inFront)
        val observer = question!!.getButton(AlertDialog.BUTTON_POSITIVE).viewTreeObserver
        ReflectionHelpers.callInstanceMethod<Unit>(observer, "dispatchOnWindowFocusChange", focus)
    }

    private fun answer(button: Int) {
        waitUntil { question != null }
        questionInFront(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        question!!.getButton(button).performClick()
    }

    private fun allow(vararg features: MiniAppFeature) =
        features.forEach { assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, it, true)) }

    private fun revoke(vararg features: MiniAppFeature) =
        features.forEach { assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, it, false)) }

    private fun grantAndroid(vararg permissions: String) = shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(*permissions)

    private fun ok(reply: JSONObject) = assertTrue(reply.optString("text", reply.toString()), reply.getBoolean("ok"))

    private fun started(activity: MiniAppActivity): ShadowActivity.IntentForResult {
        var found: ShadowActivity.IntentForResult? = null
        waitUntil {
            found = shadowOf(activity).nextStartedActivityForResult
            found != null
        }
        return found!!
    }

    private fun grantAsked(activity: MiniAppActivity, vararg results: Int) {
        waitUntil { shadowOf(activity).lastRequestedPermission != null }
        val asked = shadowOf(activity).lastRequestedPermission
        activity.onRequestPermissionsResult(MiniAppDevice.REQUEST_PERMISSION, asked.requestedPermissions, results)
    }

    // ---- Contacts ----

    @Test
    fun contactsAsksConduitThenAndroidThenListsThem() {
        contacts.add("Ada Lovelace", "+44 1234 567890", "ada@example.org")
        val probe = context.contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.LOOKUP_KEY, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
            null, null, null,
        )
        assertTrue("the fake contacts provider answers", probe != null && probe!!.count == 1)
        probe!!.close()
        val activity = runningApp()
        activity.page("""{"id":"1","device":"contacts"}""")
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { shadowOf(activity).lastRequestedPermission != null }
        val asked = shadowOf(activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.READ_CONTACTS), asked.requestedPermissions.toList())
        grantAndroid(Manifest.permission.READ_CONTACTS)
        activity.onRequestPermissionsResult(MiniAppDevice.REQUEST_PERMISSION, asked.requestedPermissions, intArrayOf(PackageManager.PERMISSION_GRANTED))
        waitUntil { replies.size == 1 }
        val reply = replies.single()
        assertTrue(reply.getBoolean("ok"))
        assertEquals(true, saved.permissions[MiniAppFeature.CONTACTS.id])
        val item = reply.getJSONObject("value").getJSONArray("items").getJSONObject(0)
        assertEquals("Ada Lovelace", item.getString("name"))
        assertEquals("+44 1234 567890", item.getJSONArray("phones").getJSONObject(0).getString("number"))
        assertEquals("ada@example.org", item.getJSONArray("emails").getJSONObject(0).getString("address"))
        assertTrue("the phone's lookup key is never handed out", item.getString("id").startsWith("p_"))

        // Already allowed and granted: no more questions.
        replies.clear()
        activity.page("""{"id":"2","device":"contacts"}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
    }

    @Test
    fun contactsRefusesWithoutTheAndroidPermission() {
        contacts.add("Ada Lovelace", phone = "+44 1234 567890")
        val activity = runningApp()
        allow(MiniAppFeature.CONTACTS)
        activity.page("""{"id":"1","device":"contacts"}""")
        grantAsked(activity, PackageManager.PERMISSION_DENIED)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Conduit needs contacts access for this. You can allow it in Settings.", replies.single().getString("text"))
    }

    @Test
    fun pickingOneContactNeedsNoPermissionAndGivesItsHandle() {
        contacts.add("Grace Hopper", "+1 555 0100")
        val activity = runningApp()
        activity.page("""{"id":"1","device":"contactsPick"}""")
        answer(AlertDialog.BUTTON_POSITIVE)
        val picked = started(activity)
        assertEquals(Intent.ACTION_PICK, picked.intent.action)
        assertEquals(ContactsContract.Contacts.CONTENT_TYPE, picked.intent.type)
        assertEquals(MiniAppDevice.REQUEST_CONTACT, picked.requestCode)
        shadowOf(activity).receiveResult(
            picked.intent, Activity.RESULT_OK,
            Intent().setData(ContactsContract.Contacts.CONTENT_URI.buildUpon().appendPath("1").build()),
        )
        waitUntil { replies.size == 1 }
        val contact = replies.single().getJSONObject("value")
        assertEquals("Grace Hopper", contact.getString("name"))
        assertTrue(contact.getString("id").startsWith("p_"))

        // Closing the picker gives the page null, not an error.
        replies.clear()
        activity.page("""{"id":"2","device":"contactsPick"}""")
        val again = started(activity)
        shadowOf(activity).receiveResult(again.intent, Activity.RESULT_CANCELED, null)
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertTrue(replies.single().isNull("value"))
    }

    @Test
    fun contactsAreAddedChangedAndDeleteAsksEachTimeUntilAlways() {
        val activity = runningApp()
        allow(MiniAppFeature.CONTACTS_WRITE)
        grantAndroid(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)

        activity.page("""{"id":"1","device":"contactsWrite","options":{"action":"add","given_name":"Alan","family_name":"Turing","phones":[{"number":"+44 20 7946 0000","label":"mobile"}]}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        val id = replies.single().getJSONObject("value").getString("id")
        assertEquals(1, contacts.count())
        assertEquals("Alan Turing", contacts.nameOf(1L))

        replies.clear()
        activity.page("""{"id":"2","device":"contactsWrite","options":{"id":"$id","given_name":"Alan M.","nickname":"Al"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals("Alan M. Turing", contacts.nameOf(1L))

        // Deleting asks first, and Cancel keeps the contact.
        allow(MiniAppFeature.CONTACTS_DELETE)
        grantAndroid(Manifest.permission.WRITE_CONTACTS)
        replies.clear()
        activity.page("""{"id":"3","device":"contactsDelete","options":{"id":"$id"}}""")
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Cancelled", replies.single().getString("text"))
        assertEquals(1, contacts.count())

        // Always allow deletes it and turns on the switch of its own.
        replies.clear()
        activity.page("""{"id":"4","device":"contactsDelete","options":{"id":"$id"}}""")
        answer(AlertDialog.BUTTON_NEUTRAL)
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals(0, contacts.count())
        assertEquals(true, saved.permissions[MiniAppFeature.CONTACTS_DELETE_ALWAYS.id])

        // Gone: the same id can't be deleted again.
        replies.clear()
        activity.page("""{"id":"5","device":"contactsDelete","options":{"id":"$id"}}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("That contact isn't on this phone any more.", replies.single().getString("text"))
    }

    @Test
    fun contactsWriteHonorsAnExplicitAction() {
        val activity = runningApp()
        allow(MiniAppFeature.CONTACTS_WRITE)
        grantAndroid(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)

        activity.page("""{"id":"1","device":"contactsWrite","options":{"action":"add","given_name":"Alan","family_name":"Turing"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        val id = replies.single().getJSONObject("value").getString("id")
        assertEquals(1, contacts.count())

        // A change with no id names no one.
        replies.clear()
        activity.page("""{"id":"2","device":"contactsWrite","options":{"action":"update","given_name":"Alan M."}}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Which contact?", replies.single().getString("text"))
        assertEquals(1, contacts.count())
        assertEquals("Alan Turing", contacts.nameOf(1L))

        // An add stays an add, even with an id sent along.
        replies.clear()
        activity.page("""{"id":"3","device":"contactsWrite","options":{"action":"add","id":"$id","given_name":"Ada","family_name":"Lovelace"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals(2, contacts.count())
        assertEquals("Alan Turing", contacts.nameOf(1L))
    }

    @Test
    fun deletingAContactAfterItsPermissionIsTakenBackChangesNothing() {
        val activity = runningApp()
        allow(MiniAppFeature.CONTACTS_WRITE, MiniAppFeature.CONTACTS_DELETE)
        grantAndroid(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)
        activity.page("""{"id":"1","device":"contactsWrite","options":{"action":"add","given_name":"Alan"}}""")
        waitUntil { replies.size == 1 }
        val id = replies.single().getJSONObject("value").getString("id")

        replies.clear()
        activity.page("""{"id":"2","device":"contactsDelete","options":{"id":"$id"}}""")
        waitUntil { question != null }
        revoke(MiniAppFeature.CONTACTS_DELETE)
        questionInFront(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        question!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals(1, contacts.count())
        assertEquals("Alan", contacts.nameOf(1L))
    }

    @Test
    fun contactsWriteNeedsBothAndroidPermissions() {
        val activity = runningApp()
        allow(MiniAppFeature.CONTACTS_WRITE)
        grantAndroid(Manifest.permission.READ_CONTACTS)
        activity.page("""{"id":"1","device":"contactsWrite","options":{"action":"add","given_name":"Alan"}}""")
        waitUntil { shadowOf(activity).lastRequestedPermission != null }
        val asked = shadowOf(activity).lastRequestedPermission
        assertEquals(
            listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS),
            asked.requestedPermissions.toList(),
        )
        activity.onRequestPermissionsResult(
            MiniAppDevice.REQUEST_PERMISSION, asked.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_GRANTED, PackageManager.PERMISSION_DENIED),
        )
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Conduit needs contacts access for this. You can allow it in Settings.", replies.single().getString("text"))
        assertEquals(0, contacts.count())
    }

    @Test
    fun contactsRefuseAfterRevokeAndIgnoreIframesWrongOriginsAndRemovedApps() {
        contacts.add("Ada Lovelace")
        val activity = runningApp()
        allow(MiniAppFeature.CONTACTS)
        grantAndroid(Manifest.permission.READ_CONTACTS)

        activity.page("""{"id":"1","device":"contacts"}""", top = false)
        activity.page("""{"id":"2","device":"contacts"}""", from = "https://example.com")
        activity.page("""{"id":"3","device":"contacts"}""", from = "null")
        activity.page("""{"id":"4","device":"contactsDeleteAlways"}""")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(replies.isEmpty())

        revoke(MiniAppFeature.CONTACTS)
        activity.page("""{"id":"5","device":"contacts"}""")
        waitUntil { replies.size == 1 }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))

        allow(MiniAppFeature.CONTACTS)
        val record = saved
        assertTrue(MiniAppActivity.remove(context, record))
        replies.clear()
        activity.page("""{"id":"6","device":"contacts"}""", app = record)
        waitUntil { replies.size == 1 }
        assertEquals("This app was removed", replies.single().getString("text"))
    }

    // ---- Calendar ----

    @Test
    fun calendarListsCalendarsAndEventsThenAddsChangesAndDeletes() {
        val base = 1_800_000_000_000L
        val dentist = calendar.seed("Dentist", base, base + 3_600_000L)
        val activity = runningApp()
        allow(MiniAppFeature.CALENDAR, MiniAppFeature.CALENDAR_WRITE, MiniAppFeature.CALENDAR_DELETE)
        grantAndroid(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)

        activity.page("""{"id":"1","device":"calendar","options":{"from":"2027-01-14T00:00:00Z","to":"2027-01-20T00:00:00Z"}}""")
        waitUntil { replies.size == 1 }
        val listed = replies.single().getJSONObject("value")
        assertEquals("Family", listed.getJSONArray("calendars").getJSONObject(0).getString("title"))
        val event = listed.getJSONArray("events").getJSONObject(0)
        assertEquals("Dentist", event.getString("title"))
        val eventId = event.getString("id")
        assertTrue(eventId.startsWith("e_"))
        val start = event.getString("start")

        // Add an event.
        replies.clear()
        activity.page("""{"id":"2","device":"calendarWrite","options":{"action":"add","title":"Lunch","start":"2027-01-15T12:00:00Z","end":"2027-01-15T13:00:00Z","alarms_min":[10]}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertTrue(replies.single().getJSONObject("value").getString("id").startsWith("e_"))
        assertTrue(calendar.events.values.any { it[Events.TITLE] == "Lunch" })

        // Change the seeded one.
        replies.clear()
        activity.page("""{"id":"3","device":"calendarWrite","options":{"action":"update","id":"$eventId","start":"$start","title":"Dentist appointment"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals("Dentist appointment", calendar.events[dentist]?.get(Events.TITLE))

        // Move it three months on: `at` is where it is now, `start` is the new time.
        replies.clear()
        activity.page("""{"id":"7","device":"calendarWrite","options":{"action":"update","id":"$eventId","at":"$start","start":"2027-04-15T10:00:00Z","end":"2027-04-15T11:00:00Z","title":"Dentist appointment"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals(app.conduit.android.phone.PhoneDates.parse("2027-04-15T10:00:00Z"), calendar.events[dentist]?.get(Events.DTSTART))

        // Delete the added event: asks first, and Cancel keeps it.
        replies.clear()
        activity.page("""{"id":"4","device":"calendarWrite","options":{"action":"add","title":"Tea","start":"2027-01-16T15:00:00Z"}}""")
        waitUntil { replies.size == 1 }
        val teaId = replies.single().getJSONObject("value").getString("id")
        val tea = calendar.events.values.first { it[Events.TITLE] == "Tea" }
        val teaStart = app.conduit.android.phone.PhoneDates.format(tea[Events.DTSTART] as Long)
        replies.clear()
        activity.page("""{"id":"5","device":"calendarDelete","options":{"id":"$teaId","start":"$teaStart"}}""")
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Cancelled", replies.single().getString("text"))
        assertTrue(calendar.events.containsKey(tea[Events._ID]))

        // Always allow deletes it and turns on the switch of its own.
        replies.clear()
        activity.page("""{"id":"6","device":"calendarDelete","options":{"id":"$teaId","start":"$teaStart"}}""")
        answer(AlertDialog.BUTTON_NEUTRAL)
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertFalse(calendar.events.containsKey(tea[Events._ID]))
        assertEquals(true, saved.permissions[MiniAppFeature.CALENDAR_DELETE_ALWAYS.id])
    }

    @Test
    fun calendarRefusesWithoutTheAndroidPermissionAndAfterRevoke() {
        val activity = runningApp()
        allow(MiniAppFeature.CALENDAR)
        activity.page("""{"id":"1","device":"calendar"}""")
        grantAsked(activity, PackageManager.PERMISSION_DENIED)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Conduit needs calendar access for this. You can allow it in Settings.", replies.single().getString("text"))

        replies.clear()
        revoke(MiniAppFeature.CALENDAR)
        activity.page("""{"id":"2","device":"calendar"}""")
        waitUntil { replies.size == 1 }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
    }

    @Test
    fun calendarRejectsARangeOverAYearAndAMissingEvent() {
        val activity = runningApp()
        allow(MiniAppFeature.CALENDAR, MiniAppFeature.CALENDAR_DELETE)
        grantAndroid(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        activity.page("""{"id":"1","device":"calendar","options":{"from":"2020-01-01","to":"2027-01-01"}}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Ask for up to a year at a time.", replies.single().getString("text"))

        replies.clear()
        activity.page("""{"id":"2","device":"calendarDelete","options":{"id":"e_nope","start":"2027-01-15T12:00:00Z"}}""")
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("That item isn't on this phone any more.", replies.single().getString("text"))
    }

    // ---- Email ----

    @Test
    fun emailOpensTheMailAppOnADraft() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"email","options":{"to":"friend@example.org","cc":["a@example.org","b@example.org"],"subject":"Hi","body":"Hello there"}}""")
        answer(AlertDialog.BUTTON_POSITIVE)
        var sent: Intent? = null
        waitUntil { sent = shadowOf(activity).nextStartedActivity; sent != null }
        assertEquals(Intent.ACTION_SENDTO, sent!!.action)
        assertEquals("mailto:", sent!!.data.toString())
        assertEquals(listOf("friend@example.org"), sent!!.getStringArrayExtra(Intent.EXTRA_EMAIL)?.toList())
        assertEquals(listOf("a@example.org", "b@example.org"), sent!!.getStringArrayExtra(Intent.EXTRA_CC)?.toList())
        assertEquals("Hi", sent!!.getStringExtra(Intent.EXTRA_SUBJECT))
        assertEquals("Hello there", sent!!.getStringExtra(Intent.EXTRA_TEXT))
        waitUntil { replies.size == 1 }
        ok(replies.single())
    }
}
