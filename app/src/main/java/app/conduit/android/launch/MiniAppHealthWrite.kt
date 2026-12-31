@file:OptIn(ExperimentalMindfulnessSessionApi::class)

package app.conduit.android.launch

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
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.BloodGlucose
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.Power
import androidx.health.connect.client.units.Pressure
import androidx.health.connect.client.units.Temperature
import androidx.health.connect.client.units.Velocity
import androidx.health.connect.client.units.Volume
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.reflect.KClass
import org.json.JSONArray
import org.json.JSONObject

/**
 * Health Connect records one mini app can add: `hermes.device.healthWrite({ records: [...] })`.
 * One permission covers all of them ([MiniAppFeature.HEALTH_WRITE]); Health Connect
 * asks for each record type on its own screen, and a record type the user didn't
 * allow there is listed in the answer's `refused` instead of being written.
 *
 * A record is `{ type, ... }` with the fields of that Health Connect record, in
 * the same units Conduit reads ([app.conduit.android.health.HealthMetric]): metres,
 * kilograms, kilocalories, milliseconds. Times are an instant like
 * `2026-12-30T08:00:00Z` or a date like `2026-12-30`; a record with a span takes
 * `start` and `end`, the others `time`.
 */
internal object MiniAppHealthWrite {
    private const val SLEEP = "sleep"
    private const val WORKOUTS = "workouts"

    /** The record each type is, and so the Health Connect permission it needs. */
    private val RECORDS: Map<String, KClass<out Record>> = linkedMapOf(
        "steps" to StepsRecord::class,
        "distance_walking_running" to DistanceRecord::class,
        "active_energy" to ActiveCaloriesBurnedRecord::class,
        "total_energy" to TotalCaloriesBurnedRecord::class,
        "floors_climbed" to FloorsClimbedRecord::class,
        "elevation_gained" to ElevationGainedRecord::class,
        "wheelchair_pushes" to WheelchairPushesRecord::class,
        "dietary_water" to HydrationRecord::class,
        "nutrition" to NutritionRecord::class,
        "heart_rate" to HeartRateRecord::class,
        "speed" to SpeedRecord::class,
        "power" to PowerRecord::class,
        "steps_cadence" to StepsCadenceRecord::class,
        "cycling_cadence" to CyclingPedalingCadenceRecord::class,
        "resting_heart_rate" to RestingHeartRateRecord::class,
        "heart_rate_variability_rmssd" to HeartRateVariabilityRmssdRecord::class,
        "oxygen_saturation" to OxygenSaturationRecord::class,
        "respiratory_rate" to RespiratoryRateRecord::class,
        "blood_pressure" to BloodPressureRecord::class,
        "body_temperature" to BodyTemperatureRecord::class,
        "basal_body_temperature" to BasalBodyTemperatureRecord::class,
        "skin_temperature" to SkinTemperatureRecord::class,
        "body_mass" to WeightRecord::class,
        "body_fat_percentage" to BodyFatRecord::class,
        "height" to HeightRecord::class,
        "lean_body_mass" to LeanBodyMassRecord::class,
        "body_water_mass" to BodyWaterMassRecord::class,
        "bone_mass" to BoneMassRecord::class,
        "vo2_max" to Vo2MaxRecord::class,
        "blood_glucose" to BloodGlucoseRecord::class,
        "basal_metabolic_rate" to BasalMetabolicRateRecord::class,
        "menstruation_period" to MenstruationPeriodRecord::class,
        "menstruation_flow" to MenstruationFlowRecord::class,
        "cervical_mucus" to CervicalMucusRecord::class,
        "ovulation_test" to OvulationTestRecord::class,
        "sexual_activity" to SexualActivityRecord::class,
        "intermenstrual_bleeding" to IntermenstrualBleedingRecord::class,
        "mindfulness" to MindfulnessSessionRecord::class,
        "planned_exercise" to PlannedExerciseSessionRecord::class,
        SLEEP to SleepSessionRecord::class,
        WORKOUTS to ExerciseSessionRecord::class,
    )

    /** Every type a page can add, in a fixed order. */
    val types: List<String> = RECORDS.keys.toList()

    /** Health Connect's write permission for [type]. */
    fun permission(type: String): String = HealthPermission.getWritePermission(RECORDS.getValue(type))

    /** The record [json] describes. Throws [PhoneException] with a sentence the page can show. */
    fun record(json: JSONObject, zone: ZoneId): Record {
        val type = (json.opt("type") as? String)?.trim().orEmpty()
        if (type !in RECORDS) throw PhoneException(trf("There is no health record called “%s”", type))
        val meta = Metadata.manualEntry()

        fun time(key: String, what: String): Instant {
            val text = (json.opt(key) as? String)?.trim().orEmpty()
            if (text.isEmpty()) throw PhoneException(trf("A “%s” record needs a %s, like 2026-12-30T08:00:00Z", type, what))
            val millis = MiniAppHealth.parseTime(text, endOfDay = false, zone)
                ?: throw PhoneException(tr("Use a date like 2026-12-30 or a time like 2026-12-30T08:00:00Z"))
            return Instant.ofEpochMilli(millis)
        }
        fun however(label: String): String = trf("A “%s” record needs %s", type, label)
        fun number(key: String, label: String): Double = (json.opt(key) as? Number)?.toDouble()
            ?: throw PhoneException(however(label))
        /** A count or a whole reading: no fractions, and inside Long's range. */
        fun whole(key: String, label: String): Long {
            val value = number(key, label)
            if (!value.isFinite() || value != Math.floor(value) || value < -9.0e18 || value > 9.0e18) {
                throw PhoneException(trf("A “%s” record needs a whole number for %s", type, label))
            }
            return value.toLong()
        }
        /** One of [allowed] when [key] is given, or null when it isn't; an unknown word is refused rather than guessed. */
        fun choice(key: String, vararg allowed: Pair<String, Int>): Int? {
            val word = (json.opt(key) as? String)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            return allowed.firstOrNull { it.first == word }?.second
                ?: throw PhoneException(trf("A “%s” record needs %s to be one of: %s", type, key, allowed.joinToString(", ") { it.first }))
        }
        fun maybe(key: String): Double? = (json.opt(key) as? Number)?.toDouble()
        fun text(key: String): String? = (json.opt(key) as? String)?.takeIf { it.isNotBlank() }
        fun offset(at: Instant): ZoneOffset = at.atZone(zone).offset
        fun span(): Triple<Instant, Instant, Pair<ZoneOffset, ZoneOffset>> {
            val start = time("start", "start time")
            val end = time("end", "end time")
            if (end.isBefore(start)) throw PhoneException(tr("The end is before the start"))
            return Triple(start, end, offset(start) to offset(end))
        }
        fun <T : Record> edge(make: (Instant, ZoneOffset, Instant, ZoneOffset) -> T): T {
            val (start, end, offsets) = span()
            return make(start, offsets.first, end, offsets.second)
        }
        fun <T : Record> instant(make: (Instant, ZoneOffset) -> T): T {
            val at = time("time", "time")
            return make(at, offset(at))
        }
        fun samples(key: String): JSONArray = json.optJSONArray(key)?.takeIf { it.length() > 0 }
            ?: throw PhoneException(however("$key"))
        fun parsed(text: String): Instant? {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return null
            return MiniAppHealth.parseTime(trimmed, endOfDay = false, zone)?.let(Instant::ofEpochMilli)
        }
        fun sampleTime(sample: JSONObject): Instant = parsed(sample.optString("time"))
            ?: throw PhoneException(tr("Each sample needs a time, like 2026-12-30T08:00:00Z"))
        fun sampleRange(): Pair<Instant, Instant> {
            val start = time("start", "start time")
            val end = time("end", "end time")
            return start to end
        }

        return when (type) {
            "steps" -> edge { s, so, e, eo -> StepsRecord(s, so, e, eo, whole("count", "count"), meta) }
            "distance_walking_running" -> edge { s, so, e, eo -> DistanceRecord(s, so, e, eo, Length.meters(number("m", "metres")), meta) }
            "active_energy" -> edge { s, so, e, eo -> ActiveCaloriesBurnedRecord(s, so, e, eo, Energy.kilocalories(number("kcal", "kcal")), meta) }
            "total_energy" -> edge { s, so, e, eo -> TotalCaloriesBurnedRecord(s, so, e, eo, Energy.kilocalories(number("kcal", "kcal")), meta) }
            "floors_climbed" -> edge { s, so, e, eo -> FloorsClimbedRecord(s, so, e, eo, whole("count", "count").toDouble(), meta) }
            "elevation_gained" -> edge { s, so, e, eo -> ElevationGainedRecord(s, so, e, eo, Length.meters(number("m", "metres")), meta) }
            "wheelchair_pushes" -> edge { s, so, e, eo -> WheelchairPushesRecord(s, so, e, eo, whole("count", "count"), meta) }
            "dietary_water" -> edge { s, so, e, eo -> HydrationRecord(s, so, e, eo, Volume.milliliters(number("mL", "millilitres")), meta) }
            "heart_rate" -> {
                val list = samples("samples")
                val samples = List(list.length()) { i ->
                    val one = list.getJSONObject(i)
                    val bpm = (one.opt("bpm") as? Number)?.toDouble() ?: throw PhoneException(tr("Each heart-rate sample needs bpm"))
                    if (!bpm.isFinite() || bpm != Math.floor(bpm) || bpm < -9.0e18 || bpm > 9.0e18) throw PhoneException(tr("Each heart-rate sample needs a whole number for bpm"))
                    HeartRateRecord.Sample(sampleTime(one), bpm.toLong())
                }
                val (start, end) = sampleRange()
                HeartRateRecord(start, offset(start), end, offset(end), samples, meta)
            }
            "speed" -> {
                val list = samples("samples")
                val samples = List(list.length()) { i ->
                    val one = list.getJSONObject(i)
                    SpeedRecord.Sample(sampleTime(one), Velocity.metersPerSecond((one.opt("mps") as? Number)?.toDouble() ?: throw PhoneException(tr("Each speed sample needs mps"))))
                }
                val (start, end) = sampleRange()
                SpeedRecord(start, offset(start), end, offset(end), samples, meta)
            }
            "steps_cadence" -> {
                val list = samples("samples")
                val samples = List(list.length()) { i ->
                    val one = list.getJSONObject(i)
                    StepsCadenceRecord.Sample(sampleTime(one), (one.opt("rate") as? Number)?.toDouble() ?: throw PhoneException(tr("Each cadence sample needs rate")))
                }
                val (start, end) = sampleRange()
                StepsCadenceRecord(start, offset(start), end, offset(end), samples, meta)
            }
            "cycling_cadence" -> {
                val list = samples("samples")
                val samples = List(list.length()) { i ->
                    val one = list.getJSONObject(i)
                    CyclingPedalingCadenceRecord.Sample(sampleTime(one), (one.opt("rpm") as? Number)?.toDouble() ?: throw PhoneException(tr("Each cadence sample needs rpm")))
                }
                val (start, end) = sampleRange()
                CyclingPedalingCadenceRecord(start, offset(start), end, offset(end), samples, meta)
            }
            "power" -> {
                val list = samples("samples")
                val samples = List(list.length()) { i ->
                    val one = list.getJSONObject(i)
                    PowerRecord.Sample(sampleTime(one), Power.watts((one.opt("watts") as? Number)?.toDouble() ?: throw PhoneException(tr("Each power sample needs watts"))))
                }
                val (start, end) = sampleRange()
                PowerRecord(start, offset(start), end, offset(end), samples, meta)
            }
            "resting_heart_rate" -> instant { t, o -> RestingHeartRateRecord(t, o, whole("bpm", "bpm"), meta) }
            "heart_rate_variability_rmssd" -> instant { t, o -> HeartRateVariabilityRmssdRecord(t, o, number("ms", "milliseconds"), meta) }
            "oxygen_saturation" -> instant { t, o -> OxygenSaturationRecord(t, o, Percentage(number("percent", "percent")), meta) }
            "respiratory_rate" -> instant { t, o -> RespiratoryRateRecord(t, o, number("rate", "rate"), meta) }
            "blood_pressure" -> instant { t, o ->
                BloodPressureRecord(t, o, meta, Pressure.millimetersOfMercury(number("systolic", "systolic")), Pressure.millimetersOfMercury(number("diastolic", "diastolic")))
            }
            "body_temperature" -> instant { t, o -> BodyTemperatureRecord(t, o, meta, Temperature.celsius(number("celsius", "celsius"))) }
            "basal_body_temperature" -> instant { t, o -> BasalBodyTemperatureRecord(t, o, meta, Temperature.celsius(number("celsius", "celsius"))) }
            "skin_temperature" -> edge { s, so, e, eo ->
                SkinTemperatureRecord(s, so, e, eo, meta, emptyList(), Temperature.celsius(number("celsius", "celsius")))
            }
            "body_mass" -> instant { t, o -> WeightRecord(t, o, Mass.kilograms(number("kg", "kilograms")), meta) }
            "body_fat_percentage" -> instant { t, o -> BodyFatRecord(t, o, Percentage(number("percent", "percent")), meta) }
            "height" -> instant { t, o -> HeightRecord(t, o, Length.meters(number("m", "metres")), meta) }
            "lean_body_mass" -> instant { t, o -> LeanBodyMassRecord(t, o, Mass.kilograms(number("kg", "kilograms")), meta) }
            "body_water_mass" -> instant { t, o -> BodyWaterMassRecord(t, o, Mass.kilograms(number("kg", "kilograms")), meta) }
            "bone_mass" -> instant { t, o -> BoneMassRecord(t, o, Mass.kilograms(number("kg", "kilograms")), meta) }
            "vo2_max" -> instant { t, o -> Vo2MaxRecord(t, o, meta, number("value", "value")) }
            "blood_glucose" -> instant { t, o -> BloodGlucoseRecord(t, o, meta, BloodGlucose.milligramsPerDeciliter(number("mgDl", "mgDl"))) }
            "basal_metabolic_rate" -> instant { t, o -> BasalMetabolicRateRecord(t, o, Power.watts(number("watts", "watts")), meta) }
            "menstruation_period" -> edge { s, so, e, eo -> MenstruationPeriodRecord(s, so, e, eo, meta) }
            "menstruation_flow" -> instant { t, o ->
                val flow = choice(
                    "flow",
                    "light" to MenstruationFlowRecord.FLOW_LIGHT,
                    "medium" to MenstruationFlowRecord.FLOW_MEDIUM,
                    "heavy" to MenstruationFlowRecord.FLOW_HEAVY,
                    "unknown" to MenstruationFlowRecord.FLOW_UNKNOWN,
                ) ?: MenstruationFlowRecord.FLOW_UNKNOWN
                MenstruationFlowRecord(t, o, meta, flow)
            }
            "cervical_mucus" -> instant { t, o ->
                val appearance = choice(
                    "appearance",
                    "dry" to CervicalMucusRecord.APPEARANCE_DRY,
                    "sticky" to CervicalMucusRecord.APPEARANCE_STICKY,
                    "creamy" to CervicalMucusRecord.APPEARANCE_CREAMY,
                    "watery" to CervicalMucusRecord.APPEARANCE_WATERY,
                    "egg white" to CervicalMucusRecord.APPEARANCE_EGG_WHITE,
                    "unusual" to CervicalMucusRecord.APPEARANCE_UNUSUAL,
                    "unknown" to CervicalMucusRecord.APPEARANCE_UNKNOWN,
                ) ?: CervicalMucusRecord.APPEARANCE_UNKNOWN
                val sensation = choice(
                    "sensation",
                    "light" to CervicalMucusRecord.SENSATION_LIGHT,
                    "medium" to CervicalMucusRecord.SENSATION_MEDIUM,
                    "heavy" to CervicalMucusRecord.SENSATION_HEAVY,
                    "unknown" to CervicalMucusRecord.SENSATION_UNKNOWN,
                ) ?: CervicalMucusRecord.SENSATION_UNKNOWN
                CervicalMucusRecord(t, o, meta, appearance, sensation)
            }
            "ovulation_test" -> instant { t, o ->
                val result = choice(
                    "result",
                    "positive" to OvulationTestRecord.RESULT_POSITIVE,
                    "high" to OvulationTestRecord.RESULT_HIGH,
                    "negative" to OvulationTestRecord.RESULT_NEGATIVE,
                    "inconclusive" to OvulationTestRecord.RESULT_INCONCLUSIVE,
                ) ?: OvulationTestRecord.RESULT_INCONCLUSIVE
                OvulationTestRecord(t, o, result, meta)
            }
            "sexual_activity" -> instant { t, o ->
                val protection = choice(
                    "protection",
                    "protected" to SexualActivityRecord.PROTECTION_USED_PROTECTED,
                    "unprotected" to SexualActivityRecord.PROTECTION_USED_UNPROTECTED,
                    "unknown" to SexualActivityRecord.PROTECTION_USED_UNKNOWN,
                ) ?: SexualActivityRecord.PROTECTION_USED_UNKNOWN
                SexualActivityRecord(t, o, meta, protection)
            }
            "intermenstrual_bleeding" -> instant { t, o -> IntermenstrualBleedingRecord(t, o, meta) }
            "mindfulness" -> edge { s, so, e, eo ->
                val kind = choice(
                    "session",
                    "meditation" to MindfulnessSessionRecord.MINDFULNESS_SESSION_TYPE_MEDITATION,
                    "breathing" to MindfulnessSessionRecord.MINDFULNESS_SESSION_TYPE_BREATHING,
                    "music" to MindfulnessSessionRecord.MINDFULNESS_SESSION_TYPE_MUSIC,
                    "movement" to MindfulnessSessionRecord.MINDFULNESS_SESSION_TYPE_MOVEMENT,
                    "unguided" to MindfulnessSessionRecord.MINDFULNESS_SESSION_TYPE_UNGUIDED,
                    "unknown" to MindfulnessSessionRecord.MINDFULNESS_SESSION_TYPE_UNKNOWN,
                ) ?: MindfulnessSessionRecord.MINDFULNESS_SESSION_TYPE_UNKNOWN
                MindfulnessSessionRecord(s, so, e, eo, meta, kind, text("title"), text("notes"))
            }
            "planned_exercise" -> edge { s, so, e, eo ->
                PlannedExerciseSessionRecord(s, so, e, eo, meta, emptyList(), exerciseType(text("activity") ?: "other"), text("title"), text("notes"))
            }
            SLEEP -> edge { s, so, e, eo ->
                val list = json.optJSONArray("stages")
                val stages = if (list == null) emptyList() else List(list.length()) { i ->
                    val one = list.getJSONObject(i)
                    val kind = when ((one.opt("stage") as? String)?.trim()?.lowercase()) {
                        "awake" -> SleepSessionRecord.STAGE_TYPE_AWAKE
                        "sleeping" -> SleepSessionRecord.STAGE_TYPE_SLEEPING
                        "out of bed" -> SleepSessionRecord.STAGE_TYPE_OUT_OF_BED
                        "light" -> SleepSessionRecord.STAGE_TYPE_LIGHT
                        "deep" -> SleepSessionRecord.STAGE_TYPE_DEEP
                        "rem" -> SleepSessionRecord.STAGE_TYPE_REM
                        "awake in bed" -> SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED
                        "unknown" -> SleepSessionRecord.STAGE_TYPE_UNKNOWN
                        else -> throw PhoneException(tr("Use awake, sleeping, out of bed, light, deep, rem or awake in bed for stage"))
                    }
                    val from = parsed(one.optString("start"))
                    val to = parsed(one.optString("end"))
                    if (from == null || to == null) throw PhoneException(tr("Each sleep stage needs a start and an end, like 2026-12-30T23:00:00Z"))
                    SleepSessionRecord.Stage(from, to, kind)
                }
                SleepSessionRecord(s, so, e, eo, meta, text("title"), text("notes"), stages)
            }
            WORKOUTS -> edge { s, so, e, eo ->
                ExerciseSessionRecord(
                    s, so, e, eo, meta, exerciseType(text("activity") ?: "other"), text("title"), text("notes"),
                )
            }
            "nutrition" -> edge { s, so, e, eo ->
                fun mass(key: String): Mass? = maybe(key)?.let { Mass.grams(it) }
                NutritionRecord(
                    startTime = s, startZoneOffset = so, endTime = e, endZoneOffset = eo,
                    protein = mass("protein_g"), totalCarbohydrate = mass("carbs_g"), totalFat = mass("fat_g"),
                    saturatedFat = mass("saturated_fat_g"), transFat = mass("trans_fat_g"), unsaturatedFat = mass("unsaturated_fat_g"),
                    monounsaturatedFat = mass("monounsaturated_fat_g"), polyunsaturatedFat = mass("polyunsaturated_fat_g"),
                    dietaryFiber = mass("fiber_g"), sugar = mass("sugar_g"), cholesterol = mass("cholesterol_g"),
                    sodium = mass("sodium_g"), potassium = mass("potassium_g"), calcium = mass("calcium_g"), iron = mass("iron_g"),
                    magnesium = mass("magnesium_g"), zinc = mass("zinc_g"), vitaminA = mass("vitamin_a_g"), vitaminB12 = mass("vitamin_b12_g"),
                    vitaminB6 = mass("vitamin_b6_g"), vitaminC = mass("vitamin_c_g"), vitaminD = mass("vitamin_d_g"),
                    vitaminE = mass("vitamin_e_g"), vitaminK = mass("vitamin_k_g"), folate = mass("folate_g"), niacin = mass("niacin_g"),
                    caffeine = mass("caffeine_g"), energy = maybe("kcal")?.let { Energy.kilocalories(it) },
                    name = text("name"), metadata = meta,
                )
            }
            else -> throw PhoneException(trf("There is no health record called “%s”", type))
        }
    }

    /** What Health Connect and the user know a workout's sport by: Conduit's own activity names. */
    private fun exerciseType(activity: String): Int = when (activity.trim().lowercase()) {
        "running" -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
        "walking" -> ExerciseSessionRecord.EXERCISE_TYPE_WALKING
        "cycling" -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING
        "swimming" -> ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL
        "hiking" -> ExerciseSessionRecord.EXERCISE_TYPE_HIKING
        "yoga" -> ExerciseSessionRecord.EXERCISE_TYPE_YOGA
        "other" -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT
        else -> throw PhoneException(trf("Use running, walking, cycling, swimming, hiking, yoga or other for activity, not “%s”", activity))
    }

    /** The read name for a workout's sport, as [app.conduit.android.health.HealthConnectSource.activityName] gives it. */
    internal fun activityName(type: Int): String = app.conduit.android.health.HealthConnectSource.activityName(type)
}
