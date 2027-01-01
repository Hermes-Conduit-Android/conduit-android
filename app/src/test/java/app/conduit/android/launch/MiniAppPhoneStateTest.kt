package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.LocaleList
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import app.conduit.android.ConduitApp
import app.conduit.android.data.Credentials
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
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.util.ReflectionHelpers

/** The phone's own details and the screen timeout. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppPhoneStateTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val context: Context get() = app
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val dir get() = File(context.filesDir, "mini-apps")
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }

    @Before
    fun reset() {
        dir.deleteRecursively()
        replies.clear()
        MiniAppAccess.writeSettings = { false }
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 60_000)
        shadowOf(context.getSystemService(PowerManager::class.java)).setCurrentThermalStatus(PowerManager.THERMAL_STATUS_NONE)
    }

    @After
    fun cleanUp() {
        MiniAppAccess.writeSettings = { context -> Settings.System.canWrite(context) }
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

    private fun allow(vararg features: MiniAppFeature) =
        features.forEach { assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, it, true)) }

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

    private fun answer(button: Int) {
        waitUntil { question != null }
        val focus = ReflectionHelpers.ClassParameter.from(Boolean::class.java, true)
        val observer = question!!.getButton(AlertDialog.BUTTON_POSITIVE).viewTreeObserver
        ReflectionHelpers.callInstanceMethod<Unit>(observer, "dispatchOnWindowFocusChange", focus)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        question!!.getButton(button).performClick()
    }

    @Test
    fun phoneDetailsAskFirstThenGiveModelLanguageStorageAndHeat() {
        shadowOf(context.getSystemService(PowerManager::class.java)).setCurrentThermalStatus(PowerManager.THERMAL_STATUS_MODERATE)
        val activity = runningApp()
        activity.page("""{"id":"1","device":"phone"}""")
        waitUntil { question != null }
        assertEquals("Allow “Timer” to do this?", shadowOf(question).title)
        assertEquals("See this phone's model, language and storage", shadowOf(question).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().toString(), replies.single().getBoolean("ok"))
        assertEquals(mapOf("phone" to true), saved.permissions)
        val value = replies.single().getJSONObject("value")
        assertEquals(Build.MANUFACTURER, value.getString("manufacturer"))
        assertEquals(Build.MODEL, value.getString("model"))
        assertEquals(Build.VERSION.SDK_INT, value.getInt("sdk"))
        val tag = LocaleList.getDefault().get(0).toLanguageTag()
        assertEquals(tag, value.getString("language"))
        assertEquals(tag, value.getJSONArray("languages").getString(0))
        val storage = value.getJSONObject("storage")
        val stat = StatFs(Environment.getDataDirectory().path)
        assertEquals(stat.totalBytes, storage.getLong("total"))
        assertEquals(stat.availableBytes, storage.getLong("free"))
        assertEquals("moderate", value.getString("thermal"))
    }

    @Test
    fun refusingPhoneDetailsLeavesTheAppUsable() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"phone"}""")
        waitUntil { question != null }
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertEquals(mapOf("phone" to false), saved.permissions)

        allow(MiniAppFeature.PHONE)
        activity.page("""{"id":"2","device":"phone"}""")
        waitUntil { replies.size == 2 }
        assertTrue(replies.last().getBoolean("ok"))
    }

    @Test
    fun screenTimeoutReadsForFreeAndSetsOnlyWithAndroidsSwitchOn() {
        val activity = runningApp()
        // Reading only needs the app's own yes; Android's Modify system settings switch isn't needed.
        activity.page("""{"id":"1","device":"screenTimeout"}""")
        waitUntil { question != null }
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().toString(), replies.single().getBoolean("ok"))
        assertEquals(60_000, replies.single().getJSONObject("value").getInt("ms"))
        assertNull(shadowOf(activity).nextStartedActivity)

        // Setting it needs the switch, which is opened when it is off.
        activity.page("""{"id":"2","device":"screenTimeout","options":{"ms":120000}}""")
        waitUntil { replies.size == 2 }
        assertFalse(replies.last().getBoolean("ok"))
        assertEquals("Allow Conduit to change system settings in Settings, then try again.", replies.last().getString("text"))
        assertEquals(Settings.ACTION_MANAGE_WRITE_SETTINGS, shadowOf(activity).nextStartedActivity?.action)
        assertEquals(60_000, Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT))

        MiniAppAccess.writeSettings = { true }
        activity.page("""{"id":"3","device":"screenTimeout","options":{"ms":120000}}""")
        waitUntil { replies.size == 3 }
        assertTrue(replies.last().toString(), replies.last().getBoolean("ok"))
        assertEquals(120_000, replies.last().getJSONObject("value").getInt("ms"))
        assertEquals(120_000, Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT))
    }

    @Test
    fun screenTimeoutRefusesBadValuesAndIsIgnoredFromFramesOtherOriginsAndAfterTakeBack() {
        val activity = runningApp()
        allow(MiniAppFeature.SCREEN_TIMEOUT)
        MiniAppAccess.writeSettings = { true }
        for (ms in listOf(10_000, 1_800_001)) {
            val before = replies.size
            activity.page("""{"id":"m$before","device":"screenTimeout","options":{"ms":$ms}}""")
            waitUntil { replies.size == before + 1 }
            assertFalse(replies.last().getBoolean("ok"))
            assertEquals("The screen timeout must be from 15 seconds to 30 minutes", replies.last().getString("text"))
        }
        assertEquals(60_000, Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT))

        activity.page("""{"id":"f1","device":"screenTimeout","options":{"ms":120000}}""", top = false)
        activity.page("""{"id":"f2","device":"screenTimeout","options":{"ms":120000}}""", from = "https://example.com")
        assertTrue(replies.size == 2)

        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.SCREEN_TIMEOUT, false))
        activity.page("""{"id":"r1","device":"screenTimeout","options":{"ms":120000}}""")
        waitUntil { replies.size == 3 }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.last().getString("text"))
        assertEquals(60_000, Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT))
    }

    @Test
    fun aRemovedAppAndALockedDashboardCannotReadThePhone() {
        val activity = runningApp()
        allow(MiniAppFeature.PHONE, MiniAppFeature.SCREEN_TIMEOUT)
        val lock = Credentials(baseUrl = "https://dash.example", mode = null, requireBiometric = true)
        (activity.application as ConduitApp).credentialStore.save(lock)
        activity.page("""{"id":"1","device":"phone"}""")
        waitUntil { replies.size == 1 }
        activity.page("""{"id":"2","device":"screenTimeout"}""")
        waitUntil { replies.size == 2 }
        assertEquals(
            listOf("Open Conduit and unlock it, then try again", "Open Conduit and unlock it, then try again"),
            replies.map { it.getString("text") },
        )

        val old = saved
        assertTrue(MiniAppActivity.remove(context, old))
        activity.page("""{"id":"3","device":"phone"}""", app = old)
        waitUntil { replies.size == 3 }
        assertEquals("This app was removed", replies.last().getString("text"))
    }
}
