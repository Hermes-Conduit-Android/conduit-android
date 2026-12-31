package app.conduit.android.launch

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.GnssStatus
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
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
import org.robolectric.shadows.ShadowActivity
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppLocationFeaturesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!
    private val question get() = (ShadowDialog.getLatestDialog() as AlertDialog?)?.takeIf { it.isShowing }
    private val locations get() = shadowOf(context.getSystemService(LocationManager::class.java))

    private val added = mutableListOf<MiniAppGeofences.Place>()
    private val removed = mutableListOf<String>()
    private val cleared = mutableListOf<Pair<String, String>>()
    private var acceptAdds = true

    private lateinit var realAdd: (Context, MiniAppGeofences.Place, (Boolean) -> Unit) -> Unit
    private lateinit var realRemove: (Context, String) -> Unit
    private lateinit var realClear: (Context, String, String) -> Unit
    private lateinit var realLocked: (Context, MiniAppRecord) -> Boolean
    private lateinit var realPlayServices: (Context) -> Boolean

    @Before
    fun reset() {
        File(context.filesDir, "mini-apps").deleteRecursively()
        replies.clear()
        added.clear()
        removed.clear()
        cleared.clear()
        acceptAdds = true
        MiniAppForeground.clear()
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_LOCATION_GPS, true)
        if (!::realAdd.isInitialized) {
            realAdd = MiniAppGeofences.add
            realRemove = MiniAppGeofences.remove
            realClear = MiniAppGeofences.clear
            realLocked = MiniAppGeofences.locked
            realPlayServices = MiniAppAccess.playServices
        }
        MiniAppGeofences.add = { _, place, done ->
            added += place
            done(acceptAdds)
        }
        MiniAppGeofences.remove = { _, requestId -> removed += requestId }
        MiniAppGeofences.clear = { _, id, instance -> cleared += id to instance }
        MiniAppGeofences.locked = { _, _ -> false }
        MiniAppAccess.playServices = { true }
    }

    @After
    fun cleanUp() {
        if (::realAdd.isInitialized) {
            MiniAppGeofences.add = realAdd
            MiniAppGeofences.remove = realRemove
            MiniAppGeofences.clear = realClear
            MiniAppGeofences.locked = realLocked
            MiniAppAccess.playServices = realPlayServices
        }
    }

    // ---- helpers, as in MiniAppActivityTest / MiniAppPageFeaturesTest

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

    private fun grantAndroid(vararg permissions: String) = shadowOf(app).grantPermissions(*permissions)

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

    private var answered: ShadowActivity.PermissionsRequest? = null

    /** Answers Android's own question for [asked]. */
    private fun MiniAppActivity.answerAndroid(vararg asked: String, grant: String? = null) {
        waitUntil { shadowOf(this).lastRequestedPermission !== answered }
        answered = shadowOf(this).lastRequestedPermission
        assertEquals(asked.toList(), answered!!.requestedPermissions.toList())
        grant?.let { grantAndroid(it) }
        ReflectionHelpers.setField(Activity::class.java, this, "mHasCurrentPermissionsRequest", false)
        onRequestPermissionsResult(answered!!.requestCode, arrayOf(*asked), asked.map { checkSelfPermission(it) }.toIntArray())
    }

    private fun moveTo(latitude: Double, longitude: Double) {
        // Each simulated fix is 120 s later than the last: a listener whose interval is 30 s rejects anything sooner.
        clockNanos = maxOf(clockNanos, SystemClock.elapsedRealtimeNanos()) + 120_000_000_000L
        locations.simulateLocation(
            Location(LocationManager.FUSED_PROVIDER).apply {
                this.latitude = latitude; this.longitude = longitude; accuracy = 12f; altitude = 30.5; speed = 1.5f; time = 1_700_000_000_000
                elapsedRealtimeNanos = clockNanos
            },
        )
        shadowOf(Looper.getMainLooper()).idle()
    }

    private var clockNanos = 0L

    private fun runningWithLocation(vararg features: MiniAppFeature): MiniAppActivity {
        val activity = runningApp()
        allow(*features)
        grantAndroid(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        locations.setProviderEnabled(LocationManager.FUSED_PROVIDER, true)
        return activity
    }

    private fun event(reply: JSONObject): JSONObject = reply.getJSONObject("event")

    private fun startService(intent: Intent): MiniAppForegroundService =
        Robolectric.buildService(MiniAppForegroundService::class.java, intent).create().startCommand(0, 1).get()

    // ---- raw GNSS and NMEA

    /** One satellite as the phone's receiver reports it in a status update. */
    private data class Sat(val svid: Int, val constellation: Int, val used: Boolean, val cn0: Float = 41.5f)

    private fun gnssStatus(vararg sats: Sat): GnssStatus {
        val builder = GnssStatus.Builder()
        sats.forEach { s ->
            // Builder.addSatellite takes the constellation type first, then the satellite id.
            builder.addSatellite(s.constellation, s.svid, s.cn0, 30f, 120f, true, true, s.used, false, 0f, false, 0f)
        }
        return builder.build()
    }

    @Test
    fun gnssAndNmeaStreamSatellitesAndRawSentencesUntilStopped() {
        val activity = runningApp()
        allow(MiniAppFeature.RAW_GNSS)
        grantAndroid(Manifest.permission.ACCESS_FINE_LOCATION)
        activity.page("""{"id":"1","device":"gnss"}""")
        waitUntil { replies.size == 1 }
        assertEquals("""{"id":"1","ok":true,"stops":true}""", replies.single().toString())

        val status = gnssStatus(
            Sat(3, GnssStatus.CONSTELLATION_GPS, true),
            Sat(21, GnssStatus.CONSTELLATION_GALILEO, false, 37.0f),
        )
        locations.simulateGnssStatus(status)
        waitUntil { replies.size == 2 }
        val seen = event(replies.last())
        assertEquals(2, seen.getInt("count"))
        assertEquals(1, seen.getInt("usedInFix"))
        val first = seen.getJSONArray("satellites").getJSONObject(0)
        assertEquals(3, first.getInt("svid"))
        assertEquals("gps", first.getString("constellation"))
        assertEquals(41.5, first.getDouble("cn0"), 0.001)
        assertEquals(true, first.getBoolean("usedInFix"))
        assertEquals("galileo", seen.getJSONArray("satellites").getJSONObject(1).getString("constellation"))

        // NMEA is its own stream and leaves the GNSS status one running.
        activity.page("""{"id":"2","device":"nmea"}""")
        waitUntil { replies.size == 3 }
        assertEquals("""{"id":"2","ok":true,"stops":true}""", replies.last().toString())
        locations.simulateNmeaMessage("${'$'}GPGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,*47", 1_234_567L)
        waitUntil { replies.size == 4 }
        assertEquals("${'$'}GPGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,*47", event(replies.last()).getString("sentence"))
        assertEquals(1_234_567L, event(replies.last()).getLong("time"))
        locations.simulateGnssStatus(status)
        waitUntil { replies.size == 5 }
        assertEquals("1", replies.last().getString("id"))

        // Stopping NMEA leaves the GNSS status stream, and stopping that ends both.
        activity.page("""{"stop":"2"}""")
        locations.simulateNmeaMessage("${'$'}GPGGA,second", 2L)
        locations.simulateGnssStatus(status)
        waitUntil { replies.size == 6 }
        assertEquals("1", replies[5].getString("id"))
        activity.page("""{"stop":"1"}""")
        locations.simulateGnssStatus(status)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(6, replies.size)
    }

    @Test
    fun rawSatelliteDataIsItsOwnYesNeedsFineLocationAndStopsWhenLeftOrTakenBack() {
        val activity = runningApp()
        activity.page("""{"id":"1","device":"gnss"}""")
        waitUntil { question != null }
        assertEquals("Read raw satellite data from the phone", shadowOf(question!!).message)
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertEquals(mapOf("rawGnss" to false), saved.permissions)

        // Allowed in Settings, but Android's own precise location permission is refused.
        allow(MiniAppFeature.RAW_GNSS)
        activity.page("""{"id":"2","device":"gnss"}""")
        activity.answerAndroid(Manifest.permission.ACCESS_FINE_LOCATION)
        waitUntil { replies.size == 2 }
        assertFalse(replies.last().getBoolean("ok"))
        assertEquals("Conduit needs location access for this. You can allow it in Settings.", replies.last().getString("text"))

        grantAndroid(Manifest.permission.ACCESS_FINE_LOCATION)
        activity.page("""{"id":"3","device":"gnss"}""")
        waitUntil { replies.size == 3 }
        assertTrue(replies.last().getBoolean("ok"))
        val status = gnssStatus(Sat(3, GnssStatus.CONSTELLATION_GPS, true))
        locations.simulateGnssStatus(status)
        waitUntil { replies.size == 4 }

        // Left: the stream pauses, and goes on when the app comes back.
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        locations.simulateGnssStatus(status)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(4, replies.size)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        locations.simulateGnssStatus(status)
        waitUntil { replies.size == 5 }

        // Taken back in Settings: it stops and tells the page.
        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.RAW_GNSS, false))
        waitUntil { replies.last().has("text") }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.last().getString("text"))
        locations.simulateGnssStatus(status)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(6, replies.size)
    }

    @Test
    fun aPhoneWithoutSatelliteNavigationSaysSo() {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_LOCATION_GPS, false)
        val activity = runningApp()
        allow(MiniAppFeature.RAW_GNSS)
        grantAndroid(Manifest.permission.ACCESS_FINE_LOCATION)
        assertTrue(MiniAppFeature.RAW_GNSS in MiniAppDevice.lacking(activity))
        activity.page("""{"id":"1","device":"nmea"}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This phone has no satellite navigation", replies.single().getString("text"))
        assertNull(question)
    }

    // ---- location in the background

    @Test
    fun backgroundLocationIsItsOwnYesAndKeepsSendingAfterTheAppLeaves() {
        val activity = runningWithLocation()
        activity.page("""{"id":"1","device":"backgroundLocation"}""")
        waitUntil { question != null }
        assertEquals("See your location while the app is in the background", shadowOf(question!!).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertEquals("""{"id":"1","ok":true,"stops":true}""", replies.single().toString())
        assertEquals(mapOf("backgroundLocation" to true), saved.permissions)
        assertEquals(MiniAppFeature.BACKGROUND_LOCATION, MiniAppForeground.showing("timer", saved.instance))
        val started = shadowOf(app).nextStartedService
        assertEquals(MiniAppForegroundService::class.java.name, started.component?.className)
        assertEquals(MiniAppFeature.BACKGROUND_LOCATION.id, started.getStringExtra(MiniAppForegroundService.EXTRA_FEATURE))
        val service = startService(started)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, service.foregroundServiceType)
        val notification = shadowOf(service).lastForegroundNotification
        assertEquals("Timer", notification.extras.getString(android.app.Notification.EXTRA_TITLE))
        assertEquals("Sharing your location", notification.extras.getString(android.app.Notification.EXTRA_TEXT))

        moveTo(51.507351, -0.127758)
        waitUntil { replies.size == 2 }
        val approx = event(replies.last()).getJSONObject("coords")
        assertEquals(51.51, approx.getDouble("latitude"), 0.0)
        assertEquals(1000.0, approx.getDouble("accuracy"), 0.0)

        // Left: it goes on, unlike location while the app is open.
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        moveTo(2.0, 2.0)
        waitUntil { replies.size == 3 }
        assertEquals(2.0, event(replies.last()).getJSONObject("coords").getDouble("latitude"), 0.01)

        // Stopped by the page: the foreground service and the location updates end.
        activity.page("""{"stop":"1"}""")
        assertNull(MiniAppForeground.showing("timer", saved.instance))
        assertEquals(MiniAppForegroundService::class.java.name, shadowOf(app).nextStoppedService.component?.className)
        assertTrue(locations.getLocationUpdateListeners(LocationManager.FUSED_PROVIDER).isEmpty())
        moveTo(3.0, 3.0)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(3, replies.size)
    }

    @Test
    fun backgroundLocationAtPreciseNeedsPreciseLocationToo() {
        val activity = runningWithLocation(MiniAppFeature.BACKGROUND_LOCATION)
        activity.page("""{"id":"1","device":"backgroundLocation","options":{"precise":true}}""")
        waitUntil { question != null }
        assertTrue(shadowOf(question!!).message.startsWith("See your precise location"))
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertEquals(mapOf("backgroundLocation" to true, "preciseLocation" to false), saved.permissions)
        assertNull(MiniAppForeground.showing("timer", saved.instance))

        allow(MiniAppFeature.PRECISE_LOCATION)
        activity.page("""{"id":"2","device":"backgroundLocation","options":{"precise":true}}""")
        waitUntil { replies.size == 2 }
        assertTrue(replies.last().getBoolean("ok"))
        moveTo(51.507351, -0.127758)
        waitUntil { replies.size == 3 }
        val coords = event(replies.last()).getJSONObject("coords")
        assertEquals(51.507351, coords.getDouble("latitude"), 0.0)
        assertEquals(12.0, coords.getDouble("accuracy"), 0.0)
    }

    @Test
    fun backgroundLocationNeedsAndroidsLocationAndEndsWhenTakenBackOrTheAppIsRemoved() {
        val activity = runningApp()
        allow(MiniAppFeature.BACKGROUND_LOCATION)
        locations.setProviderEnabled(LocationManager.FUSED_PROVIDER, true)
        activity.page("""{"id":"1","device":"backgroundLocation"}""")
        activity.answerAndroid(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Conduit needs location access for this. You can allow it in Settings.", replies.single().getString("text"))
        assertNull(shadowOf(app).nextStartedService)

        grantAndroid(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        activity.page("""{"id":"2","device":"backgroundLocation"}""")
        waitUntil { replies.size == 2 }
        assertTrue(replies.last().getBoolean("ok"))
        startService(shadowOf(app).nextStartedService)
        val record = saved
        assertTrue(MiniAppStore.setPermission(context, "timer", record.instance, MiniAppFeature.BACKGROUND_LOCATION, false))
        waitUntil { replies.last().has("text") }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.last().getString("text"))
        assertNull(MiniAppForeground.showing("timer", record.instance))
        assertEquals(MiniAppForegroundService::class.java.name, shadowOf(app).nextStoppedService.component?.className)
        assertTrue(locations.getLocationUpdateListeners(LocationManager.FUSED_PROVIDER).isEmpty())

        allow(MiniAppFeature.BACKGROUND_LOCATION)
        activity.page("""{"id":"3","device":"backgroundLocation"}""")
        waitUntil { replies.size == 4 }
        assertTrue(replies.last().getBoolean("ok"))
        assertNotNull(MiniAppForeground.showing("timer", record.instance))
        assertTrue(MiniAppActivity.remove(context, record))
        waitUntil { MiniAppForeground.showing("timer", record.instance) == null && locations.getLocationUpdateListeners(LocationManager.FUSED_PROVIDER).isEmpty() }
    }

    // ---- geofences

    private fun watchOne(activity: MiniAppActivity, options: String = """{"latitude":51.5074,"longitude":-0.1278,"radius":200,"events":"enter"}""", id: String = "1") {
        activity.page("""{"id":"$id","device":"geofence","options":$options}""")
        waitUntil { replies.any { it.getString("id") == id && it.has("ok") } }
        assertTrue(replies.last().toString(), replies.last().getBoolean("ok"))
    }

    @Test
    fun aGeofenceIsWatchedAndSendsItsCrossingsUntilStopped() {
        val activity = runningApp()
        allow(MiniAppFeature.GEOFENCE)
        grantAndroid(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        watchOne(activity)
        val place = added.single()
        assertEquals("timer", place.id)
        assertEquals(saved.instance, place.instance)
        assertEquals(51.5074, place.latitude, 0.0)
        assertEquals(-0.1278, place.longitude, 0.0)
        assertEquals(200f, place.radius)
        assertTrue(place.enter)
        assertFalse(place.exit)

        MiniAppGeofences.transition(context, "timer", saved.instance, place.requestId, true, 1_700_000_000_000L)
        waitUntil { replies.size == 2 }
        assertEquals("1", replies.last().getString("id"))
        assertEquals("enter", event(replies.last()).getString("transition"))
        assertEquals(1_700_000_000_000L, event(replies.last()).getLong("time"))

        // Several places may be watched at once.
        watchOne(activity, """{"latitude":48.8566,"longitude":2.3522,"radius":500,"events":"both"}""", id = "2")
        assertEquals(2, added.size)
        val second = added.last()
        assertTrue(second.enter && second.exit)

        // Stopping the first leaves the second, and removes only its own geofence.
        activity.page("""{"stop":"1"}""")
        assertTrue(place.requestId in removed)
        MiniAppGeofences.transition(context, "timer", saved.instance, place.requestId, true, 5L)
        MiniAppGeofences.transition(context, "timer", saved.instance, second.requestId, false, 6L)
        waitUntil { replies.size == 4 }
        assertEquals("2", replies.last().getString("id"))
        assertEquals("exit", event(replies.last()).getString("transition"))
        assertEquals(2, replies.count { it.getString("id") == "1" })
    }

    @Test
    fun geofenceIsItsOwnYesAndNeedsAllTheTimeLocation() {
        val activity = runningApp()
        grantAndroid(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION)

        // No answer yet: asking once, and a no leaves it off.
        activity.page("""{"id":"1","device":"geofence","options":{"latitude":51.5,"longitude":-0.1,"radius":200}}""")
        waitUntil { question != null }
        assertEquals("Be told when you arrive at or leave a place", shadowOf(question!!).message)
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertTrue(added.isEmpty())

        // Allowed in Settings, but Android's all-the-time location off: Settings opens for it.
        allow(MiniAppFeature.GEOFENCE)
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        activity.page("""{"id":"2","device":"geofence","options":{"latitude":51.5,"longitude":-0.1,"radius":200}}""")
        waitUntil { replies.size == 2 }
        assertFalse(replies.last().getBoolean("ok"))
        assertEquals("Allow Conduit to use your location all the time in Settings, then try again.", replies.last().getString("text"))
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(activity).nextStartedActivity?.action)
        assertTrue(added.isEmpty())
    }

    @Test
    fun geofenceNeedsFineLocationAndPlayServices() {
        val activity = runningApp()
        allow(MiniAppFeature.GEOFENCE)
        MiniAppAccess.playServices = { false }
        grantAndroid(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        assertTrue(MiniAppFeature.GEOFENCE in MiniAppDevice.lacking(activity))
        activity.page("""{"id":"1","device":"geofence","options":{"latitude":51.5,"longitude":-0.1,"radius":200}}""")
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals(
            "This phone doesn't have Google Play services, so it can't watch places in the background",
            replies.single().getString("text"),
        )
        assertTrue(added.isEmpty())

        // Play services there, but Android's precise location is refused.
        MiniAppAccess.playServices = { true }
        activity.page("""{"id":"2","device":"geofence","options":{"latitude":51.5,"longitude":-0.1,"radius":200}}""")
        activity.answerAndroid(Manifest.permission.ACCESS_FINE_LOCATION)
        waitUntil { replies.size == 2 }
        assertFalse(replies.last().getBoolean("ok"))
        assertEquals("Conduit needs location access for this. You can allow it in Settings.", replies.last().getString("text"))
        assertTrue(added.isEmpty())
    }

    @Test
    fun aGeofenceNeedsASensibleCircleAndAFailedWatchIsAnEvent() {
        val activity = runningApp()
        allow(MiniAppFeature.GEOFENCE)
        grantAndroid(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION)

        activity.page("""{"id":"1","device":"geofence","options":{"latitude":91,"longitude":0,"radius":200}}""")
        waitUntil { replies.size == 2 }
        assertTrue(replies.first().getBoolean("ok"))
        assertEquals("Say where the place is, with a latitude and longitude", event(replies.last()).getString("error"))
        assertTrue(added.isEmpty())

        activity.page("""{"id":"2","device":"geofence","options":{"latitude":51.5,"longitude":-0.1,"radius":5}}""")
        waitUntil { replies.size == 4 }
        assertEquals("The radius must be from 50 to 5000 metres", event(replies.last()).getString("error"))
        assertTrue(added.isEmpty())

        activity.page("""{"id":"3","device":"geofence","options":{"latitude":51.5,"longitude":-0.1,"radius":200,"events":"sideways"}}""")
        waitUntil { replies.size == 6 }
        assertEquals("Events can be enter, exit or both", event(replies.last()).getString("error"))
        assertTrue(added.isEmpty())

        // Play services refusing the geofence is told to the page, and nothing is left watched.
        acceptAdds = false
        activity.page("""{"id":"4","device":"geofence","options":{"latitude":51.5,"longitude":-0.1,"radius":200}}""")
        waitUntil { replies.size == 8 }
        assertEquals("Couldn't watch that place. Try again.", event(replies.last()).getString("error"))
        assertEquals(1, added.size)
        MiniAppGeofences.transition(context, "timer", saved.instance, added.single().requestId, true, 5L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(8, replies.size)
    }

    @Test
    fun takingBackTheGeofencePermissionOrRemovingTheAppRemovesItsGeofences() {
        val activity = runningApp()
        allow(MiniAppFeature.GEOFENCE)
        grantAndroid(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        cleared.clear() // The page starting clean.
        watchOne(activity)
        val place = added.single()

        assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.GEOFENCE, false))
        waitUntil { replies.last().has("text") }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.last().getString("text"))
        assertTrue(cleared.contains("timer" to saved.instance))
        MiniAppGeofences.transition(context, "timer", saved.instance, place.requestId, true, 5L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, replies.size)

        // Allowed and watched again: removing the app clears it.
        allow(MiniAppFeature.GEOFENCE)
        watchOne(activity, id = "2")
        val record = saved
        assertTrue(MiniAppActivity.remove(context, record))
        waitUntil { replies.any { it.has("text") && it.getString("text") == "This app was removed" } }
        assertEquals("timer" to record.instance, cleared.last())
        val afterRemoval = replies.size
        MiniAppGeofences.transition(context, "timer", record.instance, added.last().requestId, true, 5L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(afterRemoval, replies.size)
    }

    @Test
    fun appLockHidesGeofenceCrossings() {
        val activity = runningApp()
        allow(MiniAppFeature.GEOFENCE)
        grantAndroid(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        watchOne(activity)
        val place = added.single()
        MiniAppGeofences.locked = { _, _ -> true }
        MiniAppGeofences.transition(context, "timer", saved.instance, place.requestId, true, 5L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, replies.size)
        MiniAppGeofences.locked = { _, _ -> false }
        MiniAppGeofences.transition(context, "timer", saved.instance, place.requestId, true, 6L)
        waitUntil { replies.size == 2 }
        assertEquals("enter", event(replies.last()).getString("transition"))
    }

    // ---- the untrusted page

    @Test
    fun iframesOtherOriginsAndRemovedAppsGetNoSatellitesBackgroundLocationOrGeofences() {
        val activity = runningApp()
        allow(MiniAppFeature.RAW_GNSS, MiniAppFeature.BACKGROUND_LOCATION, MiniAppFeature.GEOFENCE)
        grantAndroid(
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        )
        locations.setProviderEnabled(LocationManager.FUSED_PROVIDER, true)
        val messages = listOf(
            """{"id":"g","device":"gnss"}""",
            """{"id":"b","device":"backgroundLocation"}""",
            """{"id":"f","device":"geofence","options":{"latitude":51.5,"longitude":-0.1,"radius":200}}""",
        )
        for (message in messages) {
            activity.page(message, top = false)
            for (from in listOf("https://example.com", "https://timer.mini-app.invalid", "null", "")) {
                activity.page(message, from = from)
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(replies.isEmpty())
        assertTrue(added.isEmpty())
        assertTrue(locations.getLocationUpdateListeners(LocationManager.FUSED_PROVIDER).isEmpty())
        assertNull(shadowOf(app).nextStartedService)

        // A removed app's page loses all three at once.
        val old = saved
        assertTrue(MiniAppActivity.remove(context, old))
        for (message in messages) {
            activity.receive(old, message, Uri.parse(MiniAppParse.origin(old.id, old.instance)), true) { replies += it }
        }
        waitUntil { replies.size == 3 }
        assertTrue(replies.all { it.getString("text") == "This app was removed" })
        assertTrue(added.isEmpty())
        assertTrue(locations.getLocationUpdateListeners(LocationManager.FUSED_PROVIDER).isEmpty())
    }
}
