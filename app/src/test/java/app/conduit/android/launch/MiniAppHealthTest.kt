package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.StepsRecord
import app.conduit.android.ConduitApp
import app.conduit.android.data.Credentials
import app.conduit.android.data.DashboardRegistry
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.InMemoryRegistryStorage
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppParse
import app.conduit.android.data.MiniAppStore
import app.conduit.android.health.HealthBucket
import app.conduit.android.health.HealthEvent
import app.conduit.android.health.HealthEventKind
import app.conduit.android.health.HealthGrain
import app.conduit.android.health.HealthMetric
import app.conduit.android.health.HealthSleepSegment
import app.conduit.android.health.HealthSleepStage
import app.conduit.android.health.HealthValue
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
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
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppHealthTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val now get() = System.currentTimeMillis()
    private val zone get() = ZoneId.systemDefault()
    private val stepsPermission = HealthPermission.getReadPermission(StepsRecord::class)

    /** What Health Connect gives in these tests. */
    private class FakeBackend : MiniAppHealth.Backend {
        val granted = mutableSetOf<String>()
        var grantOnAsk = true
        val asked = mutableListOf<Set<String>>()
        var onBuckets: (HealthMetric, HealthGrain, Long, Long) -> List<HealthBucket> = { _, _, _, _ -> emptyList() }
        var onSleep: (Long, Long) -> List<HealthSleepSegment> = { _, _ -> emptyList() }
        var onWorkouts: (Long, Long) -> List<HealthEvent> = { _, _ -> emptyList() }
        var screenClosed = 0
        /** Holds Health Connect's screen open until [onScreenClosed], as the real one does. */
        var holdAsk = false
        private var waiting: CancellableContinuation<Unit>? = null

        override suspend fun granted(): Set<String> = granted.toSet()

        override suspend fun ask(permissions: Set<String>): Set<String> {
            asked += permissions
            if (holdAsk) suspendCancellableCoroutine { answer -> waiting = answer }
            if (grantOnAsk) granted += permissions
            return granted.toSet()
        }

        override suspend fun buckets(metric: HealthMetric, grain: HealthGrain, fromMillis: Long, toMillis: Long, zone: ZoneId) =
            onBuckets(metric, grain, fromMillis, toMillis)

        override suspend fun sleep(fromMillis: Long, toMillis: Long) = onSleep(fromMillis, toMillis)
        override suspend fun workouts(fromMillis: Long, toMillis: Long) = onWorkouts(fromMillis, toMillis)
        override suspend fun insert(records: List<androidx.health.connect.client.records.Record>): Int = records.size
        override fun onScreenClosed() {
            screenClosed++
            waiting?.takeIf { it.isActive }?.resume(Unit)
            waiting = null
        }
    }

    private val backend = FakeBackend()

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
        MiniAppDevice.healthReady = { true }
        MiniAppActivity.newHealthBackend = { backend }
    }

    @After
    fun restore() {
        MiniAppDevice.healthReady = MiniAppDevice::healthAvailable
        MiniAppActivity.newHealthBackend = { HealthConnectBackend(it) }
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

    private fun MiniAppActivity.page(message: String, from: String? = null, top: Boolean = true) =
        receive(saved, message, android.net.Uri.parse(from ?: MiniAppParse.origin("timer", saved.instance)), top) { replies += it }

    private fun waitUntil(done: () -> Boolean) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(10)
        }
        throw AssertionError("nothing happened in 5 s")
    }

    private val question get() = (org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }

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

    private fun day(daysAgo: Long): String = Instant.ofEpochMilli(now - daysAgo * 24 * 3600 * 1000).atZone(zone).toLocalDate().toString()

    private fun read(types: List<String>, from: String = day(2), to: String = day(0), extra: String = "") =
        """{"id":"1","device":"healthRead","options":{"types":${JSONObject.wrap(types)},"from":"$from","to":"$to"$extra}}"""

    private fun value(): JSONObject = replies.last().getJSONObject("value")

    @Test
    fun aHealthReadAsksTheUserThenHealthConnect() {
        backend.onBuckets = { _, _, from, _ ->
            listOf(HealthBucket(from, from + 24 * 3600 * 1000, sum = 1234.0, source = "com.fit"))
        }
        val activity = runningApp()
        activity.page(read(listOf("steps")))
        waitUntil { question != null }
        assertEquals("Allow “Timer” to do this?", shadowOf(question!!).title)
        assertEquals("Read your health data\n\nThe app can send what it gets to the internet.", shadowOf(question!!).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertEquals(mapOf("healthRead" to true), saved.permissions)
        assertEquals(listOf(setOf(stepsPermission)), backend.asked)
        val value = value()
        assertEquals(zone.id, value.getString("zone"))
        val steps = value.getJSONObject("types").getJSONObject("steps")
        assertEquals("count", steps.getString("unit"))
        assertEquals("day", steps.getString("grain"))
        val bucket = steps.getJSONArray("buckets").getJSONObject(0)
        assertEquals(1234.0, bucket.getDouble("sum"), 0.001)
        assertEquals("com.fit", bucket.getString("source"))
        assertEquals(0, value.getJSONArray("refused").length())
    }

    @Test
    fun aRefusalIsRememberedAndStopsTheRead() {
        val activity = runningApp()
        activity.page(read(listOf("steps")))
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertEquals(mapOf("healthRead" to false), saved.permissions)
        assertTrue(backend.asked.isEmpty())
        activity.page(read(listOf("steps")))
        waitUntil { replies.size == 2 }
        assertNull(question)
        assertEquals(mapOf("healthRead" to false), saved.permissions)
        // Allowing the switch in Settings lets the next call through.
        allow(MiniAppFeature.HEALTH_READ)
        activity.page(read(listOf("steps")))
        waitUntil { replies.size == 3 }
        assertTrue(replies.last().getBoolean("ok"))
    }

    @Test
    fun olderHistoryIsItsOwnQuestion() {
        backend.onBuckets = { _, _, _, _ -> emptyList() }
        val activity = runningApp()
        activity.page(read(listOf("steps"), from = day(60), to = day(0)))
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { question != null && shadowOf(question!!).message != "Read your health data\n\nThe app can send what it gets to the internet." }
        assertEquals("Read health data from more than 30 days ago\n\nThe app can send what it gets to the internet.", shadowOf(question!!).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertEquals(mapOf("healthRead" to true, "healthHistory" to true), saved.permissions)
        assertEquals(setOf(stepsPermission, HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY), backend.asked.single())
        // Reading only recent days never asks for the history yes.
        backend.asked.clear()
        activity.page(read(listOf("steps"), from = day(5), to = day(0)))
        waitUntil { replies.size == 2 }
        assertNull(question)
        assertTrue("no second Health Connect ask", backend.asked.isEmpty())
    }

    @Test
    fun readingOffScreenIsItsOwnQuestion() {
        val activity = runningApp()
        allow(MiniAppFeature.HEALTH_READ)
        backend.granted += stepsPermission
        // Asking to read off screen while the app is open asks for that yes, and Health Connect's own.
        activity.page(read(listOf("steps"), extra = """, "background":true"""))
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertEquals(mapOf("healthRead" to true, "healthBackground" to true), saved.permissions)
        assertTrue(HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in backend.asked.single())

        // With the app off screen, a read is refused unless that yes was given.
        val second = runningApp()
        allow(MiniAppFeature.HEALTH_READ)
        MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.HEALTH_BACKGROUND, false)
        ReflectionHelpers.callInstanceMethod<Unit>(second, "onStop")
        second.page(read(listOf("steps")))
        waitUntil { replies.size == 2 }
        assertFalse(replies.last().getBoolean("ok"))
        assertEquals("Open the app, then try again", replies.last().getString("text"))
    }

    @Test
    fun aHealthReadOffScreenWorksOnceAllowed() {
        backend.granted += stepsPermission
        backend.granted += HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
        val activity = runningApp()
        allow(MiniAppFeature.HEALTH_READ, MiniAppFeature.HEALTH_HISTORY, MiniAppFeature.HEALTH_BACKGROUND)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        activity.page(read(listOf("steps"), from = day(60), to = day(0)))
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertNull(question)
    }

    @Test
    fun typesHealthConnectRefusesComeBackInRefused() {
        backend.grantOnAsk = false
        backend.granted += stepsPermission
        val activity = runningApp()
        allow(MiniAppFeature.HEALTH_READ)
        activity.page(read(listOf("steps", "body_mass")))
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        val value = value()
        assertEquals(listOf("steps"), value.getJSONObject("types").keys().asSequence().toList())
        assertEquals(listOf("body_mass"), (0 until value.getJSONArray("refused").length()).map { value.getJSONArray("refused").getString(it) })

        // Nothing allowed at all is an error the page can show.
        activity.page(read(listOf("body_mass")))
        waitUntil { replies.size == 2 }
        assertFalse(replies.last().getBoolean("ok"))
        assertEquals("Health Connect didn't allow any of that. You can change it in Health Connect.", replies.last().getString("text"))
    }

    @Test
    fun badOptionsSayWhatIsWrong() {
        backend.granted += stepsPermission
        val activity = runningApp()
        allow(MiniAppFeature.HEALTH_READ, MiniAppFeature.HEALTH_HISTORY)
        val bad = listOf(
            read(listOf("mood")) to "There is no health data called “mood”",
            read(listOf("steps"), from = day(0), to = day(5)) to "The end is not after the start",
            read(listOf("steps"), from = "2001-01-01", to = day(0)) to "Ask for up to a year at a time",
            read(listOf("steps"), from = "1999-12-31", to = "2000-01-02") to "Health data before 2000 can't be read",
            read(listOf("steps"), from = day(60), to = day(0), extra = ""","grain":"hour"""") to "Hourly data goes up to a month at a time. Ask for days instead.",
            read(listOf("steps"), from = "soon", to = day(0)) to "Use a date like 2026-12-01 or a time like 2026-12-01T08:00:00Z",
            read(listOf("steps"), extra = ""","grain":"minute"""") to "Use grain day or hour",
        )
        for ((call, message) in bad) {
            replies.clear()
            activity.page(call)
            waitUntil { replies.isNotEmpty() }
            assertFalse(call, replies.single().getBoolean("ok"))
            assertEquals(call, message, replies.single().getString("text"))
        }
    }

    @Test
    fun sleepAndWorkoutsComeBackAsNightsAndSessions() {
        backend.granted += HealthPermission.getReadPermission(androidx.health.connect.client.records.SleepSessionRecord::class)
        backend.granted += HealthPermission.getReadPermission(androidx.health.connect.client.records.ExerciseSessionRecord::class)
        val from = now - 24 * 3600 * 1000
        backend.onSleep = { _, _ -> listOf(HealthSleepSegment("n1", HealthSleepStage.ASLEEP, from, from + 3 * 3600 * 1000, "com.fit")) }
        backend.onWorkouts = { _, _ ->
            listOf(
                HealthEvent(
                    "w1", HealthEventKind.WORKOUT, "workout", from, from + 1800_000, source = "com.fit",
                    data = mapOf("activity" to HealthValue.Text("running"), "duration_min" to HealthValue.Number(30.0)),
                ),
            )
        }
        val activity = runningApp()
        allow(MiniAppFeature.HEALTH_READ)
        activity.page(read(listOf("sleep", "workouts")))
        waitUntil { replies.size == 1 }
        val value = value()
        val night = value.getJSONObject("types").getJSONObject("sleep").getJSONArray("nights").getJSONObject(0)
        assertEquals("com.fit", night.getString("source"))
        assertEquals(180.0, night.getJSONObject("data").getDouble("asleep"), 0.01)
        val workout = value.getJSONObject("types").getJSONArray("workouts").getJSONObject(0)
        assertEquals("running", workout.getString("activity"))
        assertEquals(30.0, workout.getDouble("duration_min"), 0.01)
        assertEquals("com.fit", workout.getString("source"))
    }

    @Test
    fun aHugeAnswerIsRefusedNotSent() {
        backend.granted += stepsPermission
        backend.onBuckets = { _, _, from, _ ->
            List(20_000) { HealthBucket(from, from + 1, sum = 1.0, source = "a-fairly-long-app-package-name") }
        }
        val activity = runningApp()
        allow(MiniAppFeature.HEALTH_READ)
        activity.page(read(listOf("steps")))
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("That's a lot of health data at once. Ask for a shorter time.", replies.single().getString("text"))
    }

    @Test
    fun wrongOriginIframeRemovedOrLockedAppGetsNoHealth() {
        backend.granted += stepsPermission
        val activity = runningApp()
        allow(MiniAppFeature.HEALTH_READ)
        val call = read(listOf("steps"))
        activity.page(call, from = "https://example.com")
        activity.page(call, from = "https://timer.mini-app.invalid")
        activity.page(call, top = false)
        // Wrong origin and iframes get no answer at all; the app's own page does.
        activity.page(call)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))

        val lock = Credentials(baseUrl = "https://dash.example", mode = null, requireBiometric = true)
        (activity.application as ConduitApp).credentialStore.save(lock)
        activity.page(call)
        waitUntil { replies.size == 2 }
        assertEquals("Open Conduit and unlock it, then try again", replies.last().getString("text"))
        (activity.application as ConduitApp).credentialStore.save(Credentials(baseUrl = "https://dash.example", mode = null))

        val loaded = saved
        val own = MiniAppParse.origin("timer", loaded.instance)
        assertTrue(MiniAppStore.delete(context, "timer", loaded.instance))
        activity.receive(loaded, call, android.net.Uri.parse(own), true) { replies += it }
        waitUntil { replies.size == 3 }
        assertEquals("This app was removed", replies.last().getString("text"))
    }

    @Test
    fun aPhoneWithoutHealthConnectSaysSo() {
        MiniAppDevice.healthReady = { false }
        val activity = runningApp()
        assertTrue(MiniAppFeature.HEALTH_READ in MiniAppDevice.lacking(activity))
        allow(MiniAppFeature.HEALTH_READ)
        activity.page(read(listOf("steps")))
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertTrue(
            replies.single().getString("text") in setOf("This phone has no Health Connect", "Health Connect needs an update. Update it, then try again."),
        )
        assertTrue(backend.asked.isEmpty())
    }

    @Test
    fun theHealthConnectScreenResultResumesTheRead() {
        // Health Connect's screen holds the read open; the activity hands its answer back to the backend waiting.
        backend.holdAsk = true
        val activity = runningApp()
        allow(MiniAppFeature.HEALTH_READ)
        activity.page(read(listOf("steps")))
        waitUntil { backend.asked.isNotEmpty() }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("the read waits for Health Connect's screen", replies.isEmpty())
        ReflectionHelpers.callInstanceMethod<Unit>(
            activity, "onActivityResult",
            ReflectionHelpers.ClassParameter.from(Int::class.java, HealthConnectBackend.REQUEST_HEALTH),
            ReflectionHelpers.ClassParameter.from(Int::class.java, Activity.RESULT_OK),
            ReflectionHelpers.ClassParameter.from(android.content.Intent::class.java, null),
        )
        waitUntil { replies.size == 1 }
        assertEquals(1, backend.screenClosed)
        assertTrue(replies.single().getBoolean("ok"))
    }

    @Test
    fun aReadThatFinishedAfterTheAppLeftTheScreenIsNotHandedOver() {
        backend.holdAsk = true
        val activity = runningApp()
        activity.page(read(listOf("steps")))
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { backend.asked.isNotEmpty() }
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        backend.onScreenClosed()
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Open the app, then try again", replies.single().getString("text"))
    }

    @Test
    fun aReadWhoseYesWasTakenBackWhileItWaitedSaysSo() {
        backend.holdAsk = true
        val activity = runningApp()
        activity.page(read(listOf("steps")))
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { backend.asked.isNotEmpty() }
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.HEALTH_READ, false))
        backend.onScreenClosed()
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        // And the older-data yes taken back the same way stops the answer too.
        replies.clear()
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.HEALTH_READ, true))
        activity.page(read(listOf("steps"), from = day(60), to = day(0)))
        answer(AlertDialog.BUTTON_POSITIVE) // health history
        waitUntil { backend.asked.size == 2 }
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.HEALTH_HISTORY, false))
        backend.onScreenClosed()
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
    }

    @Test
    fun theExtraHealthYesesCannotBeCalledOnTheirOwn() {
        val activity = runningApp()
        allow(MiniAppFeature.HEALTH_READ, MiniAppFeature.HEALTH_HISTORY, MiniAppFeature.HEALTH_BACKGROUND)
        activity.page("""{"id":"1","device":"healthBackground"}""")
        activity.page("""{"id":"2","device":"healthHistory"}""")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(replies.isEmpty())
        // A health read still goes through afterwards.
        activity.page(read(listOf("steps")))
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
    }

    @Test
    fun aHealthConnectReadThatFailsSaysWhyThePageSeesNothing() {
        backend.granted += stepsPermission
        val activity = runningApp()
        allow(MiniAppFeature.HEALTH_READ)
        backend.onBuckets = { _, _, _, _ -> throw SecurityException("revoked") }
        activity.page(read(listOf("steps")))
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Health Connect didn't allow that any more. You can change it in Health Connect.", replies.single().getString("text"))
        replies.clear()
        backend.onBuckets = { _, _, _, _ -> throw IllegalStateException("service died") }
        activity.page(read(listOf("steps")))
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Health Connect couldn't read that just now. Try again.", replies.single().getString("text"))
        replies.clear()
        backend.onSleep = { _, _ -> throw SecurityException("revoked") }
        backend.granted += HealthPermission.getReadPermission(androidx.health.connect.client.records.SleepSessionRecord::class)
        activity.page(read(listOf("sleep")))
        waitUntil { replies.size == 1 }
        assertEquals("Health Connect didn't allow that any more. You can change it in Health Connect.", replies.single().getString("text"))
    }
}
