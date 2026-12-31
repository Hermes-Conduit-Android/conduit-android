@file:OptIn(ExperimentalMindfulnessSessionApi::class)

package app.conduit.android.launch

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.health.connect.client.feature.ExperimentalMindfulnessSessionApi
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalBodyTemperatureRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyTemperatureRecord
import androidx.health.connect.client.records.BodyWaterMassRecord
import androidx.health.connect.client.records.BoneMassRecord
import androidx.health.connect.client.records.CervicalMucusRecord
import androidx.health.connect.client.records.CyclingPedalingCadenceRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.IntermenstrualBleedingRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.MenstruationFlowRecord
import androidx.health.connect.client.records.MenstruationPeriodRecord
import androidx.health.connect.client.records.MindfulnessSessionRecord
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.OvulationTestRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.PlannedExerciseSessionRecord
import androidx.health.connect.client.records.PowerRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SexualActivityRecord
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.records.StepsCadenceRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.WheelchairPushesRecord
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
import app.conduit.android.health.HealthGrain
import app.conduit.android.health.HealthMetric
import app.conduit.android.health.HealthSleepSegment
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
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
class MiniAppHealthWriteTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val spec = MiniAppParse.parse("""<meta name="conduit-app-id" content="timer"><title>Timer</title><p>hi</p>""")!!
    private val replies = mutableListOf<JSONObject>()
    private val saved get() = MiniAppStore.get(context, "timer")!!

    private class FakeBackend : MiniAppHealth.Backend {
        val granted = mutableSetOf<String>()
        var grantOnAsk = true
        val asked = mutableListOf<Set<String>>()
        val inserted = mutableListOf<Record>()
        var failInsert = false
        var beforeInsert: () -> Unit = {}

        override suspend fun granted(): Set<String> = granted.toSet()

        override suspend fun ask(permissions: Set<String>): Set<String> {
            asked += permissions
            if (grantOnAsk) granted += permissions
            return granted.toSet()
        }

        override suspend fun insert(records: List<Record>): Int {
            if (failInsert) throw PhoneException("Health Connect didn't take those records. Check the times and values.")
            beforeInsert()
            inserted += records
            return records.size
        }

        override suspend fun buckets(metric: HealthMetric, grain: HealthGrain, fromMillis: Long, toMillis: Long, zone: ZoneId) = emptyList<HealthBucket>()
        override suspend fun sleep(fromMillis: Long, toMillis: Long) = emptyList<HealthSleepSegment>()
        override suspend fun workouts(fromMillis: Long, toMillis: Long) = emptyList<HealthEvent>()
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

    private fun write(vararg records: String) =
        """{"id":"1","device":"healthWrite","options":{"records":[${records.joinToString(",")}]}}"""

    private val time = "2026-12-30T10:00:00Z"
    private val end = "2026-12-30T10:30:00Z"

    /** One valid record of every type a page can add. */
    private val payloads: Map<String, String> = mapOf(
        "steps" to """{"type":"steps","count":120,"start":"$time","end":"$end"}""",
        "distance_walking_running" to """{"type":"distance_walking_running","m":1500,"start":"$time","end":"$end"}""",
        "active_energy" to """{"type":"active_energy","kcal":120,"start":"$time","end":"$end"}""",
        "total_energy" to """{"type":"total_energy","kcal":1800,"start":"$time","end":"$end"}""",
        "floors_climbed" to """{"type":"floors_climbed","count":5,"start":"$time","end":"$end"}""",
        "elevation_gained" to """{"type":"elevation_gained","m":12,"start":"$time","end":"$end"}""",
        "wheelchair_pushes" to """{"type":"wheelchair_pushes","count":30,"start":"$time","end":"$end"}""",
        "dietary_water" to """{"type":"dietary_water","mL":350,"start":"$time","end":"$end"}""",
        "nutrition" to """{"type":"nutrition","kcal":520,"protein_g":30,"carbs_g":45,"fat_g":20,"name":"Porridge","start":"$time","end":"$end"}""",
        "heart_rate" to """{"type":"heart_rate","samples":[{"time":"$time","bpm":72}],"start":"$time","end":"$time"}""",
        "speed" to """{"type":"speed","samples":[{"time":"$time","mps":3.2}],"start":"$time","end":"$time"}""",
        "power" to """{"type":"power","samples":[{"time":"$time","watts":180}],"start":"$time","end":"$time"}""",
        "steps_cadence" to """{"type":"steps_cadence","samples":[{"time":"$time","rate":110}],"start":"$time","end":"$time"}""",
        "cycling_cadence" to """{"type":"cycling_cadence","samples":[{"time":"$time","rpm":85}],"start":"$time","end":"$time"}""",
        "resting_heart_rate" to """{"type":"resting_heart_rate","bpm":58,"time":"$time"}""",
        "heart_rate_variability_rmssd" to """{"type":"heart_rate_variability_rmssd","ms":42,"time":"$time"}""",
        "oxygen_saturation" to """{"type":"oxygen_saturation","percent":98,"time":"$time"}""",
        "respiratory_rate" to """{"type":"respiratory_rate","rate":14,"time":"$time"}""",
        "blood_pressure" to """{"type":"blood_pressure","systolic":120,"diastolic":78,"time":"$time"}""",
        "body_temperature" to """{"type":"body_temperature","celsius":36.6,"time":"$time"}""",
        "basal_body_temperature" to """{"type":"basal_body_temperature","celsius":36.2,"time":"$time"}""",
        "skin_temperature" to """{"type":"skin_temperature","celsius":33.5,"start":"$time","end":"$end"}""",
        "body_mass" to """{"type":"body_mass","kg":72.4,"time":"$time"}""",
        "body_fat_percentage" to """{"type":"body_fat_percentage","percent":22.5,"time":"$time"}""",
        "height" to """{"type":"height","m":1.75,"time":"$time"}""",
        "lean_body_mass" to """{"type":"lean_body_mass","kg":54,"time":"$time"}""",
        "body_water_mass" to """{"type":"body_water_mass","kg":40,"time":"$time"}""",
        "bone_mass" to """{"type":"bone_mass","kg":3.1,"time":"$time"}""",
        "vo2_max" to """{"type":"vo2_max","value":44,"time":"$time"}""",
        "blood_glucose" to """{"type":"blood_glucose","mgDl":95,"time":"$time"}""",
        "basal_metabolic_rate" to """{"type":"basal_metabolic_rate","watts":150,"time":"$time"}""",
        "menstruation_period" to """{"type":"menstruation_period","start":"$time","end":"$end"}""",
        "menstruation_flow" to """{"type":"menstruation_flow","flow":"medium","time":"$time"}""",
        "cervical_mucus" to """{"type":"cervical_mucus","appearance":"creamy","sensation":"light","time":"$time"}""",
        "ovulation_test" to """{"type":"ovulation_test","result":"positive","time":"$time"}""",
        "sexual_activity" to """{"type":"sexual_activity","protection":"protected","time":"$time"}""",
        "intermenstrual_bleeding" to """{"type":"intermenstrual_bleeding","time":"$time"}""",
        "mindfulness" to """{"type":"mindfulness","session":"meditation","title":"Evening","start":"$time","end":"$end"}""",
        "planned_exercise" to """{"type":"planned_exercise","activity":"running","title":"Morning run","start":"$time","end":"$end"}""",
        "sleep" to """{"type":"sleep","stages":[{"stage":"deep","start":"$time","end":"$end"}],"start":"$time","end":"$end"}""",
        "workouts" to """{"type":"workouts","activity":"running","start":"$time","end":"$end"}""",
    )

    @Test
    fun everyTypeHealthConnectLetsAnAppAddHasARecord() {
        assertEquals(MiniAppHealthWrite.types.toSet(), payloads.keys)
        val zone = ZoneId.systemDefault()
        val expected = mapOf(
            "steps" to StepsRecord::class, "distance_walking_running" to DistanceRecord::class,
            "active_energy" to ActiveCaloriesBurnedRecord::class, "total_energy" to TotalCaloriesBurnedRecord::class,
            "floors_climbed" to FloorsClimbedRecord::class, "elevation_gained" to ElevationGainedRecord::class,
            "wheelchair_pushes" to WheelchairPushesRecord::class, "dietary_water" to HydrationRecord::class,
            "nutrition" to NutritionRecord::class, "heart_rate" to HeartRateRecord::class, "speed" to SpeedRecord::class,
            "power" to PowerRecord::class, "steps_cadence" to StepsCadenceRecord::class, "cycling_cadence" to CyclingPedalingCadenceRecord::class,
            "resting_heart_rate" to RestingHeartRateRecord::class,
            "heart_rate_variability_rmssd" to HeartRateVariabilityRmssdRecord::class,
            "oxygen_saturation" to OxygenSaturationRecord::class, "respiratory_rate" to RespiratoryRateRecord::class,
            "blood_pressure" to BloodPressureRecord::class, "body_temperature" to BodyTemperatureRecord::class,
            "basal_body_temperature" to BasalBodyTemperatureRecord::class, "skin_temperature" to SkinTemperatureRecord::class,
            "body_mass" to WeightRecord::class, "body_fat_percentage" to BodyFatRecord::class, "height" to HeightRecord::class,
            "lean_body_mass" to LeanBodyMassRecord::class, "body_water_mass" to BodyWaterMassRecord::class,
            "bone_mass" to BoneMassRecord::class, "vo2_max" to Vo2MaxRecord::class, "blood_glucose" to BloodGlucoseRecord::class,
            "basal_metabolic_rate" to BasalMetabolicRateRecord::class, "menstruation_period" to MenstruationPeriodRecord::class,
            "menstruation_flow" to MenstruationFlowRecord::class, "cervical_mucus" to CervicalMucusRecord::class,
            "ovulation_test" to OvulationTestRecord::class, "sexual_activity" to SexualActivityRecord::class,
            "intermenstrual_bleeding" to IntermenstrualBleedingRecord::class, "mindfulness" to MindfulnessSessionRecord::class,
            "planned_exercise" to PlannedExerciseSessionRecord::class, "sleep" to SleepSessionRecord::class,
            "workouts" to ExerciseSessionRecord::class,
        )
        assertEquals(expected.keys, MiniAppHealthWrite.types.toSet())
        for ((type, json) in payloads) {
            val record = MiniAppHealthWrite.record(JSONObject(json), zone)
            assertEquals(type, expected.getValue(type), record::class)
            // Each has its own Health Connect write permission; the permission the page is asked for is that one.
            assertEquals(HealthPermission.getWritePermission(expected.getValue(type)), MiniAppHealthWrite.permission(type))
            assertTrue(MiniAppHealthWrite.permission(type).startsWith("android.permission.health.WRITE_"))
        }
        // The values land in the record as the units say.
        val mass = MiniAppHealthWrite.record(JSONObject(payloads.getValue("body_mass")), zone) as WeightRecord
        assertEquals(72.4, mass.weight.inKilograms, 0.001)
        val steps = MiniAppHealthWrite.record(JSONObject(payloads.getValue("steps")), zone) as StepsRecord
        assertEquals(120L, steps.count)
        val food = MiniAppHealthWrite.record(JSONObject(payloads.getValue("nutrition")), zone) as NutritionRecord
        assertEquals(30.0, food.protein?.inGrams ?: 0.0, 0.001)
        assertEquals(520.0, food.energy?.inKilocalories ?: 0.0, 0.001)
    }

    @Test
    fun aWriteAsksTheUserThenHealthConnectAndAddsTheRecords() {
        val activity = runningApp()
        activity.page(write(payloads.getValue("body_mass"), payloads.getValue("steps")))
        waitUntil { question != null }
        assertEquals("Allow “Timer” to do this?", shadowOf(question!!).title)
        assertEquals("Add records to Health Connect", shadowOf(question!!).message)
        answer(AlertDialog.BUTTON_POSITIVE)
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertEquals(mapOf("healthWrite" to true), saved.permissions)
        assertEquals(
            listOf(setOf(HealthPermission.getWritePermission(WeightRecord::class), HealthPermission.getWritePermission(StepsRecord::class))),
            backend.asked.map { it.toSet() },
        )
        assertEquals(2, backend.inserted.size)
        assertEquals(2, replies.single().getJSONObject("value").getInt("written"))
        assertEquals(0, replies.single().getJSONObject("value").getJSONArray("refused").length())
    }

    @Test
    fun aTypeHealthConnectRefusesIsLeftOutAndListed() {
        backend.grantOnAsk = false
        backend.granted += HealthPermission.getWritePermission(WeightRecord::class)
        val activity = runningApp()
        allow(MiniAppFeature.HEALTH_WRITE)
        activity.page(write(payloads.getValue("body_mass"), payloads.getValue("steps")))
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        val value = replies.single().getJSONObject("value")
        assertEquals(1, value.getInt("written"))
        assertEquals(listOf("steps"), (0 until value.getJSONArray("refused").length()).map { value.getJSONArray("refused").getString(it) })
        assertEquals(1, backend.inserted.size)
        assertTrue(backend.inserted.single() is WeightRecord)
        // Nothing allowed at all is an error the page can show, and nothing is written.
        backend.inserted.clear()
        activity.page(write(payloads.getValue("steps")))
        waitUntil { replies.size == 2 }
        assertFalse(replies.last().getBoolean("ok"))
        assertEquals("Health Connect didn't allow any of that. You can change it in Health Connect.", replies.last().getString("text"))
        assertTrue(backend.inserted.isEmpty())
    }

    @Test
    fun badRecordsAreRefusedBeforeAnythingIsWritten() {
        backend.granted += HealthPermission.getWritePermission(WeightRecord::class)
        val activity = runningApp()
        allow(MiniAppFeature.HEALTH_WRITE)
        val bad = listOf(
            write("""{"type":"mood","value":5,"time":"$time"}""") to "There is no health record called “mood”",
            write("""{"type":"body_mass","kg":72}""") to "A “body_mass” record needs a time, like 2026-12-30T08:00:00Z",
            write("""{"type":"body_mass","time":"$time"}""") to "A “body_mass” record needs kilograms",
            write("""{"type":"steps","count":10,"start":"$end","end":"$time"}""") to "The end is before the start",
            write("""{"type":"body_mass","kg":72,"time":"soon"}""") to "Use a date like 2026-12-30 or a time like 2026-12-30T08:00:00Z",
            """{"id":"1","device":"healthWrite","options":{}}""" to "Send the records as an array in records",
        )
        for ((call, message) in bad) {
            replies.clear()
            activity.page(call)
            waitUntil { replies.isNotEmpty() }
            assertFalse(call, replies.single().getBoolean("ok"))
            assertEquals(call, message, replies.single().getString("text"))
        }
        assertTrue(backend.inserted.isEmpty())
    }

    @Test
    fun valuesHealthConnectWouldRefuseAreRefusedWithASentence() {
        backend.granted += HealthPermission.getWritePermission(StepsRecord::class)
        val activity = runningApp()
        allow(MiniAppFeature.HEALTH_WRITE)
        // A fraction isn't silently cut down to a whole step count.
        activity.page(write("""{"type":"steps","count":120.9,"start":"$time","end":"$end"}"""))
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("A “steps” record needs a whole number for count", replies.single().getString("text"))
        // An unrecognised word isn't turned into some other answer.
        backend.granted += HealthPermission.getWritePermission(MenstruationFlowRecord::class)
        replies.clear()
        activity.page(write("""{"type":"menstruation_flow","flow":"lots","time":"$time"}"""))
        waitUntil { replies.size == 1 }
        assertEquals("A “menstruation_flow” record needs flow to be one of: light, medium, heavy, unknown", replies.single().getString("text"))
        // A record Health Connect's own constructor refuses (a zero-length span) is a sentence, not a crash.
        replies.clear()
        activity.page(write("""{"type":"steps","count":10,"start":"$time","end":"$time"}"""))
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Health Connect didn't take those records. Check the times and values.", replies.single().getString("text"))
        // And an unknown workout or sleep stage is named.
        replies.clear()
        backend.granted += HealthPermission.getWritePermission(ExerciseSessionRecord::class)
        activity.page(write("""{"type":"workouts","activity":"juggling","start":"$time","end":"$end"}"""))
        waitUntil { replies.size == 1 }
        assertEquals("Use running, walking, cycling, swimming, hiking, yoga or other for activity, not “juggling”", replies.single().getString("text"))
        assertTrue(backend.inserted.isEmpty())
    }

    @Test
    fun aWriteHealthConnectTookIsReportedEvenIfTheAppLeavesOrTheYesGoes() {
        backend.granted += HealthPermission.getWritePermission(WeightRecord::class)
        val activity = runningApp()
        allow(MiniAppFeature.HEALTH_WRITE)
        backend.beforeInsert = {
            assertTrue(MiniAppStore.setPermission(context, "timer", saved.instance, MiniAppFeature.HEALTH_WRITE, false))
        }
        activity.page(write(payloads.getValue("body_mass")))
        waitUntil { replies.size == 1 }
        assertTrue(replies.single().getBoolean("ok"))
        assertEquals(1, replies.single().getJSONObject("value").getInt("written"))
        // The next write is refused because the yes is gone.
        backend.beforeInsert = {}
        activity.page(write(payloads.getValue("body_mass")))
        waitUntil { replies.size == 2 }
        assertFalse(replies.last().getBoolean("ok"))
        assertEquals(1, backend.inserted.size)
    }

    @Test
    fun aWriteHealthConnectTurnsDownSaysSo() {
        backend.granted += HealthPermission.getWritePermission(WeightRecord::class)
        backend.failInsert = true
        val activity = runningApp()
        allow(MiniAppFeature.HEALTH_WRITE)
        activity.page(write(payloads.getValue("body_mass")))
        waitUntil { replies.size == 1 }
        assertFalse(replies.single().getBoolean("ok"))
        assertEquals("Health Connect didn't take those records. Check the times and values.", replies.single().getString("text"))
    }

    @Test
    fun aRefusalIsRememberedAndWrongPagesGetNothing() {
        val activity = runningApp()
        val call = write(payloads.getValue("body_mass"))
        activity.page(call, from = "https://example.com")
        activity.page(call, top = false)
        activity.page(call)
        answer(AlertDialog.BUTTON_NEGATIVE)
        waitUntil { replies.size == 1 }
        assertEquals("This app isn't allowed to do that. You can allow it in Settings > Mini apps.", replies.single().getString("text"))
        assertEquals(mapOf("healthWrite" to false), saved.permissions)
        assertTrue(backend.inserted.isEmpty())
        activity.page(call)
        waitUntil { replies.size == 2 }
        assertNull(question)
        // Off screen needs the app open, and a locked dashboard needs the unlock.
        allow(MiniAppFeature.HEALTH_WRITE)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStop")
        activity.page(call)
        waitUntil { replies.size == 3 }
        assertEquals("Open the app, then try again", replies.last().getString("text"))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "onStart")
        (activity.application as ConduitApp).credentialStore.save(
            Credentials(baseUrl = "https://dash.example", mode = null, requireBiometric = true),
        )
        activity.page(call)
        waitUntil { replies.size == 4 }
        assertEquals("Open Conduit and unlock it, then try again", replies.last().getString("text"))
        assertTrue(backend.inserted.isEmpty())
    }
}
