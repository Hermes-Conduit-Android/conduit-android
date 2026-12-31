package app.conduit.android.launch

import android.Manifest
import android.content.pm.PackageManager
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Looper
import app.conduit.android.ConduitApp
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppParse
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
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSensorManager
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppSensorsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val manager get() = context.getSystemService(SensorManager::class.java)!!

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
        MiniAppSensors.playServices = { true }
        MiniAppDevice.healthReady = { true }
    }

    @After
    fun restore() {
        MiniAppSensors.playServices = MiniAppSensors::hasPlayServices
        MiniAppDevice.healthReady = MiniAppDevice::healthAvailable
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

    private fun MiniAppActivity.page(message: String) =
        receive(saved, message, android.net.Uri.parse(MiniAppParse.origin("timer", saved.instance)), true) { replies += it }

    /** Runs the main looper until [done]. */
    private fun waitUntil(done: () -> Boolean) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(10)
        }
        throw AssertionError("nothing happened in 5 s")
    }

    private fun allow(vararg features: MiniAppFeature) =
        features.forEach { assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, it, true)) }

    private fun addSensor(type: Int) {
        shadowOf(manager).addSensor(ShadowSensor.newInstance(type))
        if (type == Sensor.TYPE_HEART_RATE) haveHeartRateHardware()
    }

    /** The heart-rate hardware the phone reports; the sensor itself only shows once its permission is granted. */
    private fun haveHeartRateHardware() = shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_SENSOR_HEART_RATE, true)

    private var answered: org.robolectric.shadows.ShadowActivity.PermissionsRequest? = null

    /** Answers Android's own question for [asked]. */
    private fun MiniAppActivity.answerAndroid(vararg asked: String, grant: String? = null) {
        waitUntil { shadowOf(this).lastRequestedPermission !== answered }
        answered = shadowOf(this).lastRequestedPermission
        assertEquals(asked.toList(), answered!!.requestedPermissions.toList())
        grant?.let { shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(it) }
        ReflectionHelpers.setField(Activity::class.java, this, "mHasCurrentPermissionsRequest", false)
        onRequestPermissionsResult(answered!!.requestCode, arrayOf(*asked), asked.map { checkSelfPermission(it) }.toIntArray())
    }

    private fun event(value: Float, type: Int) = ShadowSensorManager.createSensorEvent(1, type).apply { values[0] = value }

    @Test
    fun aPhoneWithoutTheSensorsSaysWhatIsMissing() {
        val activity = runningApp()
        val lacking = MiniAppDevice.lacking(activity)
        for (feature in listOf(MiniAppFeature.STEPS, MiniAppFeature.LIGHT, MiniAppFeature.PRESSURE, MiniAppFeature.HEART_RATE)) {
            assertTrue("$feature should be lacking", feature in lacking)
        }
        for ((feature, message) in listOf(
            MiniAppFeature.STEPS to "This phone has no step counter",
            MiniAppFeature.LIGHT to "This phone has no light sensor",
            MiniAppFeature.PRESSURE to "This phone has no pressure sensor",
            MiniAppFeature.HEART_RATE to "This phone has no heart rate sensor",
        )) {
            allow(feature)
            replies.clear()
            activity.page("""{"id":"1","device":"${feature.id}"}""")
            waitUntil { replies.size == 1 }
            assertFalse(replies.single().getBoolean("ok"))
            assertEquals(message, replies.single().getString("text"))
        }
        // A phone that has the light sensor is offered it, and the page's list leaves out only what is missing.
        addSensor(Sensor.TYPE_LIGHT)
        assertFalse(MiniAppFeature.LIGHT in MiniAppDevice.lacking(activity))
        val bridged = MiniAppParse.withBridge("<p>x</p>", "B", lacking = MiniAppDevice.lacking(activity))
        val no = Regex("no=\\[([^]]*)]").find(bridged)!!.groupValues[1].split(",").map { it.trim('\'') }.toSet()
        assertEquals(setOf("scan", "steps", "pressure", "heartRate"), no)
    }

    @Test
    fun aPhoneWithoutPlayServicesHasNoActivityRecognition() {
        MiniAppSensors.playServices = { false }
        val activity = runningApp()
        assertTrue(MiniAppFeature.ACTIVITY in MiniAppDevice.lacking(activity))
        allow(MiniAppFeature.ACTIVITY)
        activity.page("""{"id":"1","device":"activity"}""")
        waitUntil { replies.size == 1 }
        assertEquals("This phone has no Google Play services", replies.single().getString("text"))
        // What Play services calls each activity, as the page sees it.
        assertEquals("walking", MiniAppSensors.activityName(com.google.android.gms.location.DetectedActivity.WALKING))
        assertEquals("still", MiniAppSensors.activityName(com.google.android.gms.location.DetectedActivity.STILL))
        assertEquals("unknown", MiniAppSensors.activityName(999))
    }

    @Test
    fun lightReadingsArriveUntilThePageStopsThem() {
        addSensor(Sensor.TYPE_LIGHT)
        val activity = runningApp()
        allow(MiniAppFeature.LIGHT)
        activity.page("""{"id":"1","device":"light"}""")
        waitUntil { replies.size == 1 }
        assertEquals(true, replies.single().getBoolean("ok"))
        assertEquals(true, replies.single().getBoolean("stops"))
        val listener = shadowOf(manager).listeners.single()
        listener.onSensorChanged(event(120.5f, Sensor.TYPE_LIGHT))
        waitUntil { replies.size == 2 }
        assertEquals(120.5, replies[1].getJSONObject("event").getDouble("lux"), 0.01)
        // A reading that arrives twice from one event is never kept past the stop.
        activity.page("""{"stop":"1"}""")
        assertTrue(shadowOf(manager).listeners.isEmpty())
    }

    @Test
    fun leavingTheAppStopsASensorAndComingBackStartsItAgain() {
        addSensor(Sensor.TYPE_PRESSURE)
        val activity = runningApp()
        allow(MiniAppFeature.PRESSURE)
        activity.page("""{"id":"1","device":"pressure"}""")
        waitUntil { replies.size == 1 }
        assertEquals(1, shadowOf(manager).listeners.size)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        assertTrue(shadowOf(manager).listeners.isEmpty())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        assertEquals(1, shadowOf(manager).listeners.size)
        shadowOf(manager).listeners.single().onSensorChanged(event(1013.2f, Sensor.TYPE_PRESSURE))
        waitUntil { replies.size == 2 }
        assertEquals(1013.2, replies[1].getJSONObject("event").getDouble("hPa"), 0.01)
        // Taking the permission back ends it and tells the page.
        MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.PRESSURE, false)
        waitUntil { shadowOf(manager).listeners.isEmpty() }
        waitUntil { replies.size == 3 }
        assertFalse(replies.last().getBoolean("ok"))
        assertEquals("1", replies.last().getString("id"))
        // And a new call while it is off is refused.
        activity.page("""{"id":"2","device":"pressure"}""")
        waitUntil { replies.size == 4 }
        assertFalse(replies.last().getBoolean("ok"))
    }

    @Test
    fun stepsNeedActivityRecognitionFirst() {
        addSensor(Sensor.TYPE_STEP_COUNTER)
        val activity = runningApp()
        allow(MiniAppFeature.STEPS)
        activity.page("""{"id":"1","device":"steps"}""")
        activity.answerAndroid(Manifest.permission.ACTIVITY_RECOGNITION)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Conduit needs activity recognition for this. You can allow it in Settings.", replies.single().getString("text"))
        assertTrue(shadowOf(manager).listeners.isEmpty())
        // Android's yes is a yes: the next call starts, with no second question.
        activity.page("""{"id":"2","device":"steps"}""")
        activity.answerAndroid(Manifest.permission.ACTIVITY_RECOGNITION, grant = Manifest.permission.ACTIVITY_RECOGNITION)
        waitUntil { replies.size == 2 }
        assertEquals(true, replies[1].getBoolean("ok"))
        val listener = shadowOf(manager).listeners.single()
        // The step counter counts from boot: the page gets the steps since its call started.
        listener.onSensorChanged(event(4000f, Sensor.TYPE_STEP_COUNTER))
        listener.onSensorChanged(event(4012f, Sensor.TYPE_STEP_COUNTER))
        waitUntil { replies.size == 4 }
        assertEquals(0, replies[2].getJSONObject("event").getInt("steps"))
        assertEquals(12, replies[3].getJSONObject("event").getInt("steps"))
    }

    @Test
    fun theStepsCountRunsFromTheStartOfTheCallAcrossAPause() {
        addSensor(Sensor.TYPE_STEP_COUNTER)
        val activity = runningApp()
        allow(MiniAppFeature.STEPS)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        activity.page("""{"id":"1","device":"steps"}""")
        waitUntil { replies.size == 1 }
        shadowOf(manager).listeners.single().onSensorChanged(event(4000f, Sensor.TYPE_STEP_COUNTER))
        shadowOf(manager).listeners.single().onSensorChanged(event(4012f, Sensor.TYPE_STEP_COUNTER))
        waitUntil { replies.size == 3 }
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        assertTrue(shadowOf(manager).listeners.isEmpty())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        shadowOf(manager).listeners.single().onSensorChanged(event(4020f, Sensor.TYPE_STEP_COUNTER))
        waitUntil { replies.size == 4 }
        assertEquals(20, replies[3].getJSONObject("event").getInt("steps"))
        // A new call starts its own count.
        activity.page("""{"stop":"1"}""")
        activity.page("""{"id":"2","device":"steps"}""")
        waitUntil { replies.size == 5 }
        shadowOf(manager).listeners.single().onSensorChanged(event(4100f, Sensor.TYPE_STEP_COUNTER))
        waitUntil { replies.size == 6 }
        assertEquals(0, replies[5].getJSONObject("event").getInt("steps"))
    }

    @Test
    fun heartRateNeedsBodySensorsFirst() {
        addSensor(Sensor.TYPE_HEART_RATE)
        val activity = runningApp()
        allow(MiniAppFeature.HEART_RATE)
        activity.page("""{"id":"1","device":"heartRate"}""")
        activity.answerAndroid(Manifest.permission.BODY_SENSORS)
        waitUntil { replies.size == 1 }
        assertEquals("Conduit needs body sensors access for this. You can allow it in Settings.", replies.single().getString("text"))
        activity.page("""{"id":"2","device":"heartRate"}""")
        activity.answerAndroid(Manifest.permission.BODY_SENSORS, grant = Manifest.permission.BODY_SENSORS)
        waitUntil { replies.size == 2 }
        assertEquals(true, replies[1].getBoolean("ok"))
        val listener = shadowOf(manager).listeners.single()
        // A reading of zero means the sensor isn't on the skin yet: nothing is sent.
        listener.onSensorChanged(event(0f, Sensor.TYPE_HEART_RATE))
        listener.onSensorChanged(event(72f, Sensor.TYPE_HEART_RATE))
        waitUntil { replies.size == 3 }
        assertEquals(72.0, replies[2].getJSONObject("event").getDouble("bpm"), 0.01)
    }

    private val question get() = (org.robolectric.shadows.ShadowDialog.getLatestDialog() as android.app.AlertDialog?)?.takeIf { it.isShowing }

    @Test
    fun aRefusedSensorIsNeverAskedAgainAndALockedAppGetsNothing() {
        addSensor(Sensor.TYPE_LIGHT)
        val activity = runningApp()
        activity.page("""{"id":"1","device":"light"}""")
        waitUntil { question != null }
        assertEquals("Allow “Timer” to do this?", shadowOf(question!!).title)
        assertEquals("See the light level", shadowOf(question!!).message)
        question!!.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick()
        waitUntil { replies.size == 1 }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertEquals(mapOf("light" to false), saved.permissions)
        assertTrue(shadowOf(manager).listeners.isEmpty())
        // A locked dashboard still closes the whole bridge.
        allow(MiniAppFeature.PRESSURE)
        addSensor(Sensor.TYPE_PRESSURE)
        (activity.application as ConduitApp).credentialStore.save(
            app.conduit.android.data.Credentials(baseUrl = "https://dash.example", mode = null, requireBiometric = true),
        )
        activity.page("""{"id":"2","device":"pressure"}""")
        waitUntil { replies.size == 2 }
        assertEquals("Open Conduit and unlock it, then try again", replies.last().getString("text"))
        assertTrue(shadowOf(manager).listeners.isEmpty())
    }
}
