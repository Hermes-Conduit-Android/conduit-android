package app.conduit.android.launch

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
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
import android.provider.CallLog
import android.provider.Settings
import android.provider.Telephony
import android.telephony.TelephonyManager
import android.widget.TextView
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

/** Texts as the SMS provider holds them; the authority is `sms`, as `Telephony.Sms.CONTENT_URI` uses. */
class FakeSmsProvider : ContentProvider() {
    private val rows = mutableListOf<Map<String, Any?>>()

    fun add(from: String, body: String, date: Long, type: Int = Telephony.Sms.MESSAGE_TYPE_INBOX, read: Int = 1) {
        rows.add(
            mapOf(
                Telephony.Sms._ID to rows.size + 1L, Telephony.Sms.ADDRESS to from, Telephony.Sms.BODY to body,
                Telephony.Sms.DATE to date, Telephony.Sms.READ to read, Telephony.Sms.TYPE to type,
            ),
        )
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor {
        val columns = projection ?: arrayOf()
        return MatrixCursor(columns).apply { rows.forEach { r -> addRow(columns.map { r[it] }) } }
    }

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int = 0
}

/** The call log, as `CallLog.Calls` presents it. */
class FakeCallLogProvider : ContentProvider() {
    private var nextId = 1L
    val rows = linkedMapOf<Long, MutableMap<String, Any?>>()

    fun seed(number: String, name: String?, type: Int, date: Long, seconds: Long): Long {
        val id = nextId++
        rows[id] = mutableMapOf(
            CallLog.Calls._ID to id, CallLog.Calls.NUMBER to number, CallLog.Calls.CACHED_NAME to name,
            CallLog.Calls.TYPE to type, CallLog.Calls.DATE to date, CallLog.Calls.DURATION to seconds,
        )
        return id
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor {
        val columns = projection ?: arrayOf()
        return MatrixCursor(columns).apply { rows.values.forEach { r -> addRow(columns.map { r[it] }) } }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        values ?: return null
        val id = nextId++
        val row = mutableMapOf<String, Any?>(CallLog.Calls._ID to id)
        for (key in values.keySet()) row[key] = values.get(key)
        rows[id] = row
        return ContentUris.withAppendedId(CallLog.Calls.CONTENT_URI, id)
    }

    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int {
        val id = args?.firstOrNull()?.toLongOrNull() ?: return 0
        return if (rows.remove(id) != null) 1 else 0
    }

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int = 0
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppPhoneTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val replies = mutableListOf<JSONObject>()
    private val sent = mutableListOf<Pair<String, String>>()
    private val realSendText = MiniAppPhone.sendText
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }
    private lateinit var sms: FakeSmsProvider
    private lateinit var calls: FakeCallLogProvider

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
        replies.clear()
        sms = Robolectric.setupContentProvider(FakeSmsProvider::class.java, "sms")
        calls = Robolectric.setupContentProvider(FakeCallLogProvider::class.java, CallLog.AUTHORITY)
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY, true)
        sent.clear()
        MiniAppPhone.sendText = { _, to, text -> sent += to to text }
    }

    @After
    fun restore() {
        MiniAppPhone.sendText = realSendText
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

    private fun grantAndroid(vararg permissions: String) = shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(*permissions)

    private fun ok(reply: JSONObject) = assertTrue(reply.optString("text", reply.toString()), reply.getBoolean("ok"))

    private fun refused(reply: JSONObject, text: String) {
        assertFalse(reply.getBoolean("ok"))
        assertEquals(text, reply.getString("text"))
    }

    // ---- Texts ----

    @Test
    fun smsAsksConduitThenAndroidAndExplainsRestrictedSettingsWhenAndroidBlocksIt() {
        sms.add("+44 1234 567890", "See you at six", 1_800_000_000_000L)
        val activity = runningApp()
        activity.page("""{"id":"1","device":"sms"}""")
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { shadowOf(activity).lastRequestedPermission != null }
        val asked = shadowOf(activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.READ_SMS), asked.requestedPermissions.toList())
        activity.onRequestPermissionsResult(MiniAppDevice.REQUEST_PERMISSION, asked.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED))
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Turn on access for Conduit in Settings. If Android says it's restricted, allow restricted settings for Conduit first.")
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(activity).nextStartedActivity.action)

        // Once Android allows it, the list comes through.
        grantAndroid(Manifest.permission.READ_SMS)
        replies.clear()
        activity.page("""{"id":"2","device":"sms"}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        val item = replies.single().getJSONObject("value").getJSONArray("items").getJSONObject(0)
        assertEquals("+44 1234 567890", item.getString("from"))
        assertEquals("See you at six", item.getString("body"))
        assertEquals(false, item.getBoolean("sent"))

        replies.clear()
        activity.page("""{"id":"3","device":"sms","options":{"mms":true}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), MiniAppPhone.MMS_ROLE)
    }

    @Test
    fun smsConfirmationShowsTheWholeText() {
        val activity = runningApp()
        allow(MiniAppFeature.SMS_SEND)
        grantAndroid(Manifest.permission.SEND_SMS)
        val text = "a".repeat(200) + " the end"
        activity.page("""{"id":"1","device":"smsSend","options":{"to":"+44 1234 567890","text":"$text"}}""")
        waitUntil { question != null }
        val shown = question!!.findViewById<TextView>(android.R.id.message)?.text?.toString().orEmpty()
        assertTrue(shown, shown.contains(text))
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Cancelled")
        assertTrue(sent.isEmpty())
    }

    @Test
    fun smsSendAsksEachTimeUntilAlwaysAndRecordsTheText() {
        val activity = runningApp()
        allow(MiniAppFeature.SMS_SEND)
        grantAndroid(Manifest.permission.SEND_SMS)

        // Cancelled: nothing sent.
        activity.page("""{"id":"1","device":"smsSend","options":{"to":"+44 1234 567890","text":"On my way"}}""")
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Cancelled")
        assertTrue(sent.isEmpty())

        // Allowed once: sent, and the next one asks again.
        replies.clear()
        activity.page("""{"id":"2","device":"smsSend","options":{"to":"+44 1234 567890","text":"On my way"}}""")
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals(listOf("+44 1234 567890" to "On my way"), sent)

        // Always allow: remembered as its own switch, and the next one sends without asking.
        replies.clear()
        activity.page("""{"id":"3","device":"smsSend","options":{"to":"+44 1234 567890","text":"Second"}}""")
        answer(AlertDialog.BUTTON_NEUTRAL)
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals(true, saved.permissions[MiniAppFeature.SMS_SEND_ALWAYS.id])

        replies.clear()
        activity.page("""{"id":"4","device":"smsSend","options":{"to":"+44 1234 567890","text":"Third"}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals("Third", sent.last().second)

        replies.clear()
        activity.page("""{"id":"5","device":"smsSend","options":{"to":"12","text":"","mms":true}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), MiniAppPhone.MMS_ROLE)
    }

    @Test
    fun smsWatchListensOnlyWhileTheAppIsOpen() {
        val activity = runningApp()
        allow(MiniAppFeature.SMS_WATCH)
        grantAndroid(Manifest.permission.RECEIVE_SMS)
        val smsIntent = Intent(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
        assertFalse(shadowOf(RuntimeEnvironment.getApplication()).hasReceiverForIntent(smsIntent))

        activity.page("""{"id":"1","device":"smsWatch"}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertEquals(true, replies.single().getBoolean("stops"))
        assertTrue(shadowOf(RuntimeEnvironment.getApplication()).hasReceiverForIntent(smsIntent))

        // Leaving the app stops the receiver; coming back starts it again.
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(shadowOf(RuntimeEnvironment.getApplication()).hasReceiverForIntent(smsIntent))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(shadowOf(RuntimeEnvironment.getApplication()).hasReceiverForIntent(smsIntent))

        // The page can stop it itself.
        activity.page("""{"stop":"1"}""")
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(shadowOf(RuntimeEnvironment.getApplication()).hasReceiverForIntent(smsIntent))
    }

    // ---- Calls ----

    @Test
    fun callPlaceAsksEachTimeAndOpensTheDialer() {
        val activity = runningApp()
        allow(MiniAppFeature.CALL_PLACE)
        grantAndroid(Manifest.permission.CALL_PHONE)

        activity.page("""{"id":"1","device":"callPlace","options":{"number":"+44 1234 567890"}}""")
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Cancelled")
        assertNull(shadowOf(activity).nextStartedActivity)

        replies.clear()
        activity.page("""{"id":"2","device":"callPlace","options":{"number":"+44 1234 567890"}}""")
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        ok(replies.single())
        val dialled = shadowOf(activity).nextStartedActivity
        assertNotNull(dialled)
        assertEquals(Intent.ACTION_CALL, dialled.action)
        assertEquals("tel", dialled.data?.scheme)
        assertEquals("+44 1234 567890", dialled.data?.schemeSpecificPart)

        replies.clear()
        activity.page("""{"id":"3","device":"callPlace","options":{"number":"not a number"}}""")
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "That number can't be called.")
    }

    @Test
    fun callAnswerNeedsItsPermissionAndAPhone() {
        val activity = runningApp()
        allow(MiniAppFeature.CALL_ANSWER)
        activity.page("""{"id":"1","device":"callAnswer","options":{"action":"answer"}}""")
        waitUntil { shadowOf(activity).lastRequestedPermission != null }
        val asked = shadowOf(activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.ANSWER_PHONE_CALLS), asked.requestedPermissions.toList())
        activity.onRequestPermissionsResult(MiniAppDevice.REQUEST_PERMISSION, asked.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED))
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Conduit needs phone access for this. You can allow it in Settings.")

        grantAndroid(Manifest.permission.ANSWER_PHONE_CALLS)
        replies.clear()
        activity.page("""{"id":"2","device":"callAnswer","options":{"action":"later"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Say whether to answer or end the call.")
    }

    @Test @Config(sdk = [26])
    fun endingACallIsRefusedBeforeAndroid9() {
        val activity = runningApp()
        allow(MiniAppFeature.CALL_ANSWER)
        grantAndroid(Manifest.permission.ANSWER_PHONE_CALLS)
        activity.page("""{"id":"1","device":"callAnswer","options":{"action":"end"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Ending a call needs Android 9 or newer.")
    }

    @Test
    fun phoneGivesStateNetworkAndNumber() {
        val activity = runningApp()
        allow(MiniAppFeature.PHONE)
        grantAndroid(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_PHONE_NUMBERS)
        shadowOf(activity.getSystemService(TelephonyManager::class.java)).apply {
            setCallState(TelephonyManager.CALL_STATE_RINGING)
            setSimState(TelephonyManager.SIM_STATE_READY)
            setNetworkOperatorName("Test Mobile")
            setSimOperatorName("Test SIM")
            setDataNetworkType(TelephonyManager.NETWORK_TYPE_LTE)
            setLine1Number("+44 1234 567890")
        }
        activity.page("""{"id":"1","device":"phone"}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        val phone = replies.single().getJSONObject("value")
        assertEquals("ringing", phone.getString("callState"))
        assertEquals("ready", phone.getString("simState"))
        assertEquals("Test Mobile", phone.getString("operator"))
        assertEquals("Test SIM", phone.getString("simOperator"))
        assertEquals("4g", phone.getString("network"))
        assertEquals("+44 1234 567890", phone.getJSONArray("numbers").getString(0))
    }

    // ---- Call log ----

    @Test
    fun callLogListsAddsAndDeletesWithConfirmation() {
        val existing = calls.seed("+44 1234 567890", "Mum", CallLog.Calls.MISSED_TYPE, 1_800_000_000_000L, 0)
        val activity = runningApp()
        allow(MiniAppFeature.CALL_LOG, MiniAppFeature.CALL_LOG_ADD, MiniAppFeature.CALL_LOG_DELETE)
        grantAndroid(Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG)

        activity.page("""{"id":"1","device":"callLog"}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        val listed = replies.single().getJSONObject("value").getJSONArray("items").getJSONObject(0)
        assertEquals("+44 1234 567890", listed.getString("number"))
        assertEquals("Mum", listed.getString("name"))
        assertEquals("missed", listed.getString("type"))

        replies.clear()
        activity.page("""{"id":"2","device":"callLogAdd","options":{"number":"+44 20 7946 0000","name":"Work","type":"out","seconds":42}}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        val added = replies.single().getJSONObject("value").getString("id").toLong()
        assertEquals(CallLog.Calls.OUTGOING_TYPE, calls.rows[added]?.get(CallLog.Calls.TYPE))
        assertEquals(42L, calls.rows[added]?.get(CallLog.Calls.DURATION))

        // Deleting asks first, and Cancel keeps it.
        replies.clear()
        activity.page("""{"id":"3","device":"callLogDelete","options":{"id":"$existing"}}""")
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Cancelled")
        assertTrue(calls.rows.containsKey(existing))

        replies.clear()
        activity.page("""{"id":"4","device":"callLogDelete","options":{"id":"$added"}}""")
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        ok(replies.single())
        assertFalse(calls.rows.containsKey(added))

        replies.clear()
        activity.page("""{"id":"5","device":"callLogDelete","options":{"id":"$added"}}""")
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        refused(replies.single(), "That call isn't in your call log any more.")
    }

    // ---- Accounts ----

    @Test
    fun accountsListsThemAndNeedsTheAndroidPermission() {
        val activity = runningApp()
        allow(MiniAppFeature.ACCOUNTS)
        activity.page("""{"id":"1","device":"accounts"}""")
        waitUntil { shadowOf(activity).lastRequestedPermission != null }
        val asked = shadowOf(activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.GET_ACCOUNTS), asked.requestedPermissions.toList())
        activity.onRequestPermissionsResult(MiniAppDevice.REQUEST_PERMISSION, asked.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED))
        waitUntil { replies.size == 1 }
        refused(replies.single(), "Conduit needs access to accounts for this. You can allow it in Settings.")

        grantAndroid(Manifest.permission.GET_ACCOUNTS)
        shadowOf(AccountManager.get(context)).addAccount(Account("ada@example.org", "com.example"))
        replies.clear()
        activity.page("""{"id":"2","device":"accounts"}""")
        waitUntil { replies.size == 1 }
        ok(replies.single())
        val item = replies.single().getJSONObject("value").getJSONArray("items").getJSONObject(0)
        assertEquals("ada@example.org", item.getString("name"))
        assertEquals("com.example", item.getString("type"))
    }

    // ---- No phone service ----

    @Test
    fun aPhoneWithoutAPhoneServiceIsToldSoAndMissesTheFeatures() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY, false)
        val activity = runningApp()
        assertTrue(MiniAppFeature.SMS in MiniAppDevice.lacking(activity))
        assertFalse(MiniAppFeature.ACCOUNTS in MiniAppDevice.lacking(activity))
        allow(MiniAppFeature.SMS_SEND)
        activity.page("""{"id":"1","device":"smsSend","options":{"to":"+44 1234 567890","text":"Hi"}}""")
        waitUntil { replies.size == 1 }
        refused(replies.single(), "This phone can't make calls or send texts")
    }
}
