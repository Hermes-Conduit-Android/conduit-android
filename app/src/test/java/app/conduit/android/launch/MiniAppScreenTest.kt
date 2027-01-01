package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Looper
import android.view.WindowManager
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

/** Hiding the app from screenshots and recording, and what the screen can show. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppScreenTest {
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

    private fun MiniAppActivity.secure() = (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0

    // ---- keeping the app out of screenshots

    @Test
    fun secureAsksItsOwnYesAndHoldsUntilStoppedReloadedClosedOrTakenBack() {
        val activity = runningApp()
        assertFalse(activity.secure())
        activity.page("""{"id":"1","device":"secure"}""")
        waitUntil { question != null }
        assertEquals("Allow “Timer” to do this?", shadowOf(question).title)
        assertEquals("Keep the app out of screenshots and screen recordings", shadowOf(question).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertTrue(replies.single().getBoolean("stops"))
        assertTrue(activity.secure())
        assertEquals(mapOf("secure" to true), saved.permissions)

        // stop() lets screenshots be taken again.
        activity.page("""{"stop":"1"}""")
        waitUntil { !activity.secure() }

        // Leaving the app pauses it, coming back puts it on again.
        activity.page("""{"id":"2","device":"secure"}""")
        waitUntil { replies.size == 2 }
        assertTrue(activity.secure())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        assertFalse(activity.secure())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        waitUntil { activity.secure() }

        // Loading the page again drops it.
        ReflectionHelpers.getField<MiniAppDevice>(activity, "device").reset()
        waitUntil { !activity.secure() }

        // Taking the permission back drops it and tells the page.
        activity.page("""{"id":"3","device":"secure"}""")
        waitUntil { replies.size == 3 }
        assertTrue(activity.secure())
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.SECURE, false))
        waitUntil { !activity.secure() }
        waitUntil { replies.size == 4 }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.last().getString("text"))
    }

    @Test
    fun refusingSecureLeavesScreenshotsAloneAndFramesGetNothing() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"secure"}""")
        waitUntil { question != null }
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertFalse(activity.secure())
        assertEquals(mapOf("secure" to false), saved.permissions)

        allow(MiniAppFeature.SECURE)
        activity.page("""{"id":"2","device":"secure"}""", top = false)
        activity.page("""{"id":"3","device":"secure"}""", from = "https://example.com")
        assertTrue(replies.size == 1)
        assertFalse(activity.secure())
    }

    // ---- the display

    @Test
    fun displayAsksItsOwnYesGivesTheScreenAndTakesAColourMode() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"display"}""")
        waitUntil { question != null }
        assertEquals("See the screen's size, refresh rate and colour mode", shadowOf(question).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().toString(), replies.single().getBoolean("ok"))
        val value = replies.single().getJSONObject("value")
        assertTrue(value.getInt("width") > 0)
        assertTrue(value.getInt("height") > 0)
        assertTrue(value.getDouble("density") > 0.0)
        assertTrue(value.getDouble("refreshRate") >= 0.0)
        assertFalse(value.getBoolean("hdr"))
        assertTrue(value.getJSONArray("hdrTypes").length() >= 0)
        assertFalse(value.getBoolean("wideColorGamut"))
        assertEquals("standard", value.getString("colorMode"))

        activity.page("""{"id":"2","device":"display","options":{"colorMode":"hdr"}}""")
        waitUntil { replies.size == 2 }
        assertEquals(ActivityInfo.COLOR_MODE_HDR, activity.window.colorMode)
        assertEquals("hdr", replies.last().getJSONObject("value").getString("colorMode"))

        activity.page("""{"id":"3","device":"display","options":{"colorMode":"wide"}}""")
        waitUntil { replies.size == 3 }
        assertEquals(ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT, activity.window.colorMode)
        assertEquals("wide", replies.last().getJSONObject("value").getString("colorMode"))

        activity.page("""{"id":"4","device":"display","options":{"colorMode":"neon"}}""")
        waitUntil { replies.size == 4 }
        assertFalse(replies.last().getBoolean("ok"))
        assertEquals("The colour mode can be standard, wide or hdr", replies.last().getString("text"))
    }

    @Test
    fun displayIsRefusedFromFramesOtherOriginsATakenBackSwitchARemovedAppAndALockedDashboard() {
        val activity = runningApp()
        allow(MiniAppFeature.DISPLAY)
        activity.page("""{"id":"1","device":"display"}""", top = false)
        activity.page("""{"id":"2","device":"display"}""", from = "https://example.com")
        assertTrue(replies.isEmpty())

        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.DISPLAY, false))
        activity.page("""{"id":"3","device":"display"}""")
        waitUntil { replies.size == 1 }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))

        val lock = Credentials(baseUrl = "https://dash.example", mode = null, requireBiometric = true)
        (activity.application as ConduitApp).credentialStore.save(lock)
        allow(MiniAppFeature.DISPLAY)
        activity.page("""{"id":"4","device":"display"}""")
        waitUntil { replies.size == 2 }
        assertEquals("Open Conduit and unlock it, then try again", replies.last().getString("text"))

        val old = saved
        assertTrue(MiniAppActivity.remove(context, old))
        activity.page("""{"id":"5","device":"display"}""", app = old)
        waitUntil { replies.size == 3 }
        assertEquals("This app was removed", replies.last().getString("text"))
    }
}
