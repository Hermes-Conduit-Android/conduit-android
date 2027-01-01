package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Looper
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

/** One picture of the screen: the app's own yes, then Android's question every time. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppScreenCaptureTest {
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
        MiniAppScreen.reset()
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

    private fun askForAPicture(activity: MiniAppActivity): android.content.Intent {
        activity.page("""{"id":"1","device":"screenshot"}""")
        waitUntil { question != null }
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { shadowOf(activity).nextStartedActivityForResult != null }
        return shadowOf(activity).nextStartedActivityForResult.intent
    }

    // ---- the yes, the question, the picture

    @Test
    fun aPictureAsksItsOwnYesThenAndroidsQuestionAndGivesTheFrame() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"screenshot"}""")
        waitUntil { question != null }
        assertEquals("Allow “Timer” to do this?", shadowOf(question).title)
        assertEquals("See what's on the screen\n\nThe app can send what it gets to the internet.", shadowOf(question).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { shadowOf(activity).nextStartedActivityForResult != null }
        val started = shadowOf(activity).nextStartedActivityForResult
        assertEquals(MiniAppDevice.REQUEST_SCREEN, started.requestCode)
        assertEquals(mapOf("screenshot" to true), saved.permissions)
        assertNull("no service before Android says yes", shadowOf(app).nextStartedService)

        shadowOf(activity).receiveResult(started.intent, Activity.RESULT_OK, Intent())
        waitUntil { shadowOf(app).nextStartedService != null }
        val service = shadowOf(app).nextStartedService
        assertEquals(MiniAppScreenService::class.java.name, service.component?.className)

        val png = byteArrayOf(1, 2, 3, 4)
        MiniAppScreen.delivered(MiniAppScreen.Shot(640, 1280, png))
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        val value = replies.single().getJSONObject("value")
        assertEquals(640, value.getInt("width"))
        assertEquals(1280, value.getInt("height"))
        assertEquals("data:image/png;base64," + android.util.Base64.encodeToString(png, android.util.Base64.NO_WRAP), value.getString("image"))
    }

    @Test
    fun theConsentAsksForTheWholeScreenAndNotForOneApp() {
        val activity = runningApp()
        allow(MiniAppFeature.SCREENSHOT)
        val consent = askForAPicture(activity)
        val wholeScreen = app.getSystemService(MediaProjectionManager::class.java)
            .createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        val key = wholeScreen.extras!!.keySet().single()
        assertEquals(
            wholeScreen.getParcelableExtra(key, MediaProjectionConfig::class.java),
            consent.getParcelableExtra(key, MediaProjectionConfig::class.java),
        )
    }

    @Test
    fun decliningAndroidsQuestionGivesNullAndReadsNoFrame() {
        val activity = runningApp()
        allow(MiniAppFeature.SCREENSHOT)
        val consent = askForAPicture(activity)
        shadowOf(activity).receiveResult(consent, Activity.RESULT_CANCELED, null)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertEquals(JSONObject.NULL, replies.single().get("value"))
        assertNull("nothing is captured when Android's question is declined", shadowOf(app).nextStartedService)
    }

    @Test
    fun aFrameThatCantBeReadSaysSoInPlainWords() {
        val activity = runningApp()
        allow(MiniAppFeature.SCREENSHOT)
        val consent = askForAPicture(activity)
        shadowOf(activity).receiveResult(consent, Activity.RESULT_OK, Intent())
        waitUntil { shadowOf(app).nextStartedService != null }
        MiniAppScreen.delivered(null)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Conduit couldn't capture the screen. Try again.", replies.single().getString("text"))
    }

    // ---- refused without the app's yes

    @Test
    fun deniedLeavesTheAppWorkingAndAndroidsQuestionUnasked() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"screenshot"}""")
        waitUntil { question != null }
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertEquals(mapOf("screenshot" to false), saved.permissions)
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }

    @Test
    fun takingTheSwitchBackRefusesTheNextPicture() {
        val activity = runningApp()
        allow(MiniAppFeature.SCREENSHOT)
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.SCREENSHOT, false))
        activity.page("""{"id":"1","device":"screenshot"}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }

    @Test
    fun takingTheSwitchBackWhileAndroidsQuestionIsUpGivesNoPicture() {
        val activity = runningApp()
        allow(MiniAppFeature.SCREENSHOT)
        val consent = askForAPicture(activity)
        MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.SCREENSHOT, false)
        shadowOf(activity).receiveResult(consent, Activity.RESULT_OK, Intent())
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertNull("no frame is read once the switch is off", shadowOf(app).nextStartedService)
    }

    @Test
    fun onlyTheAppsOwnTopFrameCanAsk() {
        val activity = runningApp()
        val from = "https://other-app.mini-app.invalid"
        activity.page("""{"id":"1","device":"screenshot"}""", from = from)
        activity.page("""{"id":"2","device":"screenshot"}""", top = false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertNull(question)
        assertTrue(replies.isEmpty())
    }

    @Test
    fun aRemovedAppTakesNoPicture() {
        val activity = runningApp()
        allow(MiniAppFeature.SCREENSHOT)
        MiniAppStore.delete(context, "timer")
        activity.page("""{"id":"1","device":"screenshot"}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app was removed", replies.single().getString("text"))
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }

    // ---- the service itself

    @Test
    fun theServiceIsConduitsOwnMediaProjectionForegroundService() {
        val info = app.packageManager.getServiceInfo(ComponentName(app, MiniAppScreenService::class.java), 0)
        assertFalse("MiniAppScreenService must not be exported", info.exported)
        assertTrue(
            "MiniAppScreenService is a mediaProjection foreground service",
            info.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION != 0,
        )
    }

    @Test
    fun aSecondTapWhileAndroidsQuestionIsUpIsRefused() {
        val activity = runningApp()
        allow(MiniAppFeature.SCREENSHOT)
        val consent = askForAPicture(activity)
        activity.page("""{"id":"2","device":"screenshot"}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Already asking", replies.single().getString("text"))
        assertNotNull(consent)
    }
}
