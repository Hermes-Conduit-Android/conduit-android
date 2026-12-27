package app.conduit.android.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.aggregate.AggregationResult
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalBodyTemperatureRecord
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyTemperatureRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.request.AggregateGroupByDurationRequest
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.Period
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.roundToLong
import kotlin.reflect.KClass

/** One record of an activity total. */
internal data class HealthSpan(val start: Instant, val offset: ZoneOffset?, val end: Instant, val value: Double) {
    companion object {
        /** Adds up the records that began on [day] by their own clock. One inside another counts once. */
        fun total(spans: List<HealthSpan>, day: LocalDate, zone: ZoneId): Double? {
            val own = spans.filter { it.start.atZone(it.offset ?: zone).toLocalDate() == day }
                .sortedWith(compareBy<HealthSpan> { it.start }.thenByDescending { it.end }.thenByDescending { it.value })
            var last: Instant? = null
            return own.filter { span ->
                val inside = last?.let { span.end <= it } == true
                if (!inside) last = span.end
                !inside
            }.takeIf { it.isNotEmpty() }?.sumOf { it.value }
        }
    }
}

/**
 * Reads Health Connect where iOS reads HealthKit (`Conduit/Health/HealthKitSource.swift`).
 * Totals (steps, distance, energy, floors, nutrition) and the heart rate, weight and
 * height figures come from Health Connect's own aggregation, which merges apps that
 * record the same thing; the other readings are points bucketed on the phone
 * ([HealthSampleBuckets]).
 *
 * Written in a cloud sandbox without an Android SDK: not compiled. The calls follow
 * androidx.health.connect:health-connect-client 1.1; check them on the first build.
 */
class HealthConnectSource(context: Context) : HealthDataSource {
    private val client: HealthConnectClient by lazy { HealthConnectClient.getOrCreate(context) }

    /** How a metric is read. */
    private sealed interface Spec {
        /** A total from Health Connect's aggregation. */
        class Sum(val metric: AggregateMetric<*>, val value: (AggregationResult) -> Double?) : Spec

        /** Min, average and max from Health Connect's aggregation. */
        class Stats(
            val metrics: Set<AggregateMetric<*>>,
            val avg: (AggregationResult) -> Double?,
            val min: (AggregationResult) -> Double?,
            val max: (AggregationResult) -> Double?,
        ) : Spec

        /** Point readings bucketed here. */
        class Points(val type: KClass<out Record>, val points: (Record) -> List<HealthSample>) : Spec
    }

    private fun spec(metric: HealthMetric): Spec = when (metric) {
        HealthMetric.STEPS -> Spec.Sum(StepsRecord.COUNT_TOTAL) { it[StepsRecord.COUNT_TOTAL]?.toDouble() }
        HealthMetric.DISTANCE_WALKING_RUNNING -> Spec.Sum(DistanceRecord.DISTANCE_TOTAL) { it[DistanceRecord.DISTANCE_TOTAL]?.inMeters }
        HealthMetric.ACTIVE_ENERGY -> Spec.Sum(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL) { it[ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL]?.inKilocalories }
        HealthMetric.FLIGHTS_CLIMBED -> Spec.Sum(FloorsClimbedRecord.FLOORS_CLIMBED_TOTAL) { it[FloorsClimbedRecord.FLOORS_CLIMBED_TOTAL] }
        HealthMetric.DIETARY_ENERGY -> Spec.Sum(NutritionRecord.ENERGY_TOTAL) { it[NutritionRecord.ENERGY_TOTAL]?.inKilocalories }
        HealthMetric.DIETARY_WATER -> Spec.Sum(HydrationRecord.VOLUME_TOTAL) { it[HydrationRecord.VOLUME_TOTAL]?.inMilliliters }
        HealthMetric.DIETARY_PROTEIN -> Spec.Sum(NutritionRecord.PROTEIN_TOTAL) { it[NutritionRecord.PROTEIN_TOTAL]?.inGrams }
        HealthMetric.DIETARY_CARBOHYDRATES -> Spec.Sum(NutritionRecord.TOTAL_CARBOHYDRATE_TOTAL) { it[NutritionRecord.TOTAL_CARBOHYDRATE_TOTAL]?.inGrams }
        HealthMetric.DIETARY_FAT -> Spec.Sum(NutritionRecord.TOTAL_FAT_TOTAL) { it[NutritionRecord.TOTAL_FAT_TOTAL]?.inGrams }
        HealthMetric.DIETARY_CAFFEINE -> Spec.Sum(NutritionRecord.CAFFEINE_TOTAL) { it[NutritionRecord.CAFFEINE_TOTAL]?.inGrams?.times(1000.0) }
        HealthMetric.HEART_RATE -> Spec.Stats(
            setOf(HeartRateRecord.BPM_AVG, HeartRateRecord.BPM_MIN, HeartRateRecord.BPM_MAX),
            { it[HeartRateRecord.BPM_AVG]?.toDouble() }, { it[HeartRateRecord.BPM_MIN]?.toDouble() }, { it[HeartRateRecord.BPM_MAX]?.toDouble() },
        )
        HealthMetric.RESTING_HEART_RATE -> Spec.Stats(
            setOf(RestingHeartRateRecord.BPM_AVG, RestingHeartRateRecord.BPM_MIN, RestingHeartRateRecord.BPM_MAX),
            { it[RestingHeartRateRecord.BPM_AVG]?.toDouble() }, { it[RestingHeartRateRecord.BPM_MIN]?.toDouble() }, { it[RestingHeartRateRecord.BPM_MAX]?.toDouble() },
        )
        HealthMetric.BODY_MASS -> Spec.Stats(
            setOf(WeightRecord.WEIGHT_AVG, WeightRecord.WEIGHT_MIN, WeightRecord.WEIGHT_MAX),
            { it[WeightRecord.WEIGHT_AVG]?.inKilograms }, { it[WeightRecord.WEIGHT_MIN]?.inKilograms }, { it[WeightRecord.WEIGHT_MAX]?.inKilograms },
        )
        HealthMetric.HEIGHT -> Spec.Stats(
            setOf(HeightRecord.HEIGHT_AVG, HeightRecord.HEIGHT_MIN, HeightRecord.HEIGHT_MAX),
            { it[HeightRecord.HEIGHT_AVG]?.inMeters }, { it[HeightRecord.HEIGHT_MIN]?.inMeters }, { it[HeightRecord.HEIGHT_MAX]?.inMeters },
        )
        HealthMetric.HEART_RATE_VARIABILITY_RMSSD -> points(HeartRateVariabilityRmssdRecord::class) {
            listOf(HealthSample(it.time.toEpochMilli(), it.heartRateVariabilityMillis, origin(it)))
        }
        HealthMetric.OXYGEN_SATURATION -> points(OxygenSaturationRecord::class) { listOf(HealthSample(it.time.toEpochMilli(), it.percentage.value, origin(it))) }
        HealthMetric.RESPIRATORY_RATE -> points(RespiratoryRateRecord::class) { listOf(HealthSample(it.time.toEpochMilli(), it.rate, origin(it))) }
        HealthMetric.BLOOD_PRESSURE_SYSTOLIC -> points(BloodPressureRecord::class) { listOf(HealthSample(it.time.toEpochMilli(), it.systolic.inMillimetersOfMercury, origin(it))) }
        HealthMetric.BLOOD_PRESSURE_DIASTOLIC -> points(BloodPressureRecord::class) { listOf(HealthSample(it.time.toEpochMilli(), it.diastolic.inMillimetersOfMercury, origin(it))) }
        HealthMetric.BODY_TEMPERATURE -> points(BodyTemperatureRecord::class) { listOf(HealthSample(it.time.toEpochMilli(), it.temperature.inCelsius, origin(it))) }
        HealthMetric.BODY_FAT_PERCENTAGE -> points(BodyFatRecord::class) { listOf(HealthSample(it.time.toEpochMilli(), it.percentage.value, origin(it))) }
        HealthMetric.LEAN_BODY_MASS -> points(LeanBodyMassRecord::class) { listOf(HealthSample(it.time.toEpochMilli(), it.mass.inKilograms, origin(it))) }
        HealthMetric.VO2_MAX -> points(Vo2MaxRecord::class) { listOf(HealthSample(it.time.toEpochMilli(), it.vo2MillilitersPerMinuteKilogram, origin(it))) }
        HealthMetric.BASAL_BODY_TEMPERATURE -> points(BasalBodyTemperatureRecord::class) { listOf(HealthSample(it.time.toEpochMilli(), it.temperature.inCelsius, origin(it))) }
        HealthMetric.BLOOD_GLUCOSE -> points(BloodGlucoseRecord::class) { listOf(HealthSample(it.time.toEpochMilli(), it.level.inMilligramsPerDeciliter, origin(it))) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Record> points(type: KClass<T>, read: (T) -> List<HealthSample>): Spec =
        Spec.Points(type) { read(it as T) }

    private fun origin(record: Record): String = record.metadata.dataOrigin.packageName

    override suspend fun buckets(metric: HealthMetric, grain: HealthGrain, fromMillis: Long, toMillis: Long, zone: ZoneId): List<HealthBucket> {
        if (toMillis <= fromMillis) return emptyList()
        return when (val spec = spec(metric)) {
            is Spec.Sum -> aggregate(setOf(spec.metric), grain, fromMillis, toMillis, zone) { r ->
                spec.value(r)?.let { HealthBucket(0, 0, sum = it) }
            }
            is Spec.Stats -> aggregate(spec.metrics, grain, fromMillis, toMillis, zone) { r ->
                val avg = spec.avg(r) ?: return@aggregate null
                HealthBucket(0, 0, min = spec.min(r) ?: avg, avg = avg, max = spec.max(r) ?: avg)
            }
            is Spec.Points -> {
                val samples = readAll(spec.type, Instant.ofEpochMilli(fromMillis), Instant.ofEpochMilli(toMillis)).flatMap(spec.points)
                HealthSampleBuckets.stats(samples, grain, fromMillis, toMillis, zone)
            }
        }
    }

    /** Hourly buckets by duration from the hour [fromMillis] sits in, daily ones by local days. */
    private suspend fun aggregate(
        metrics: Set<AggregateMetric<*>>,
        grain: HealthGrain,
        fromMillis: Long,
        toMillis: Long,
        zone: ZoneId,
        bucket: (AggregationResult) -> HealthBucket?,
    ): List<HealthBucket> {
        val out = ArrayList<HealthBucket>()
        if (grain == HealthGrain.HOUR) {
            val start = HealthSampleBuckets.start(fromMillis, HealthGrain.HOUR, zone)
            val rows = client.aggregateGroupByDuration(
                AggregateGroupByDurationRequest(
                    metrics = metrics,
                    timeRangeFilter = TimeRangeFilter.between(Instant.ofEpochMilli(start), Instant.ofEpochMilli(toMillis)),
                    timeRangeSlicer = Duration.ofHours(1),
                ),
            )
            for (row in rows) {
                bucket(row.result)?.let { out.add(it.copy(startMillis = row.startTime.toEpochMilli(), endMillis = row.endTime.toEpochMilli(), source = null)) }
            }
        } else {
            val from = Instant.ofEpochMilli(fromMillis).atZone(zone).toLocalDateTime()
            val to = Instant.ofEpochMilli(toMillis).atZone(zone).toLocalDateTime()
            val rows = client.aggregateGroupByPeriod(
                AggregateGroupByPeriodRequest(
                    metrics = metrics,
                    timeRangeFilter = TimeRangeFilter.between(from, to),
                    timeRangeSlicer = Period.ofDays(1),
                ),
            )
            for (row in rows) {
                bucket(row.result)?.let {
                    out.add(it.copy(startMillis = row.startTime.atZone(zone).toInstant().toEpochMilli(), endMillis = row.endTime.atZone(zone).toInstant().toEpochMilli()))
                }
            }
        }
        return out
    }

    /**
     * Samsung Health keeps one record for the whole day and updates it in place. On some phones a
     * total by local dates misses that record and one by the hour splits it, so an app's own total
     * is added up from its records, read over a span wide enough for any time zone they began in.
     */
    override suspend fun appTotal(metric: HealthMetric, dayMillis: Long, zone: ZoneId, app: String): Double? {
        val day = Instant.ofEpochMilli(dayMillis).atZone(zone).toLocalDate()
        val records = readAll(
            recordTypes(metric).single(),
            day.minusDays(2).atStartOfDay(zone).toInstant(),
            day.plusDays(3).atStartOfDay(zone).toInstant(),
            setOf(DataOrigin(app)),
        )
        return HealthSpan.total(records.mapNotNull(::span), day, zone)
    }

    private fun span(record: Record): HealthSpan? = when (record) {
        is StepsRecord -> HealthSpan(record.startTime, record.startZoneOffset, record.endTime, record.count.toDouble())
        is DistanceRecord -> HealthSpan(record.startTime, record.startZoneOffset, record.endTime, record.distance.inMeters)
        is FloorsClimbedRecord -> HealthSpan(record.startTime, record.startZoneOffset, record.endTime, record.floors)
        is ActiveCaloriesBurnedRecord -> HealthSpan(record.startTime, record.startZoneOffset, record.endTime, record.energy.inKilocalories)
        else -> null
    }

    private suspend fun <T : Record> readAll(type: KClass<T>, from: Instant, to: Instant, origins: Set<DataOrigin> = emptySet()): List<T> {
        val out = ArrayList<T>()
        var token: String? = null
        do {
            val response = client.readRecords(
                ReadRecordsRequest(
                    recordType = type, timeRangeFilter = TimeRangeFilter.between(from, to),
                    dataOriginFilter = origins, pageSize = 5000, pageToken = token,
                ),
            )
            out.addAll(response.records)
            token = response.pageToken
        } while (!token.isNullOrEmpty())
        return out
    }

    override suspend fun sleepSegments(fromMillis: Long, toMillis: Long): List<HealthSleepSegment> {
        val sessions = readAll(SleepSessionRecord::class, Instant.ofEpochMilli(fromMillis), Instant.ofEpochMilli(toMillis))
        val out = ArrayList<HealthSleepSegment>()
        for (session in sessions) {
            val source = origin(session)
            val watch = session.metadata.device?.type == Device.TYPE_WATCH
            if (session.stages.isEmpty()) {
                out.add(HealthSleepSegment(session.metadata.id, HealthSleepStage.ASLEEP, session.startTime.toEpochMilli(), session.endTime.toEpochMilli(), source, watch))
                continue
            }
            session.stages.forEachIndexed { i, stage ->
                val kind = when (stage.stage) {
                    SleepSessionRecord.STAGE_TYPE_SLEEPING -> HealthSleepStage.ASLEEP
                    SleepSessionRecord.STAGE_TYPE_LIGHT -> HealthSleepStage.CORE
                    SleepSessionRecord.STAGE_TYPE_DEEP -> HealthSleepStage.DEEP
                    SleepSessionRecord.STAGE_TYPE_REM -> HealthSleepStage.REM
                    SleepSessionRecord.STAGE_TYPE_AWAKE, SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED -> HealthSleepStage.AWAKE
                    // Out of bed and unknown stages say nothing about this night.
                    else -> return@forEachIndexed
                }
                out.add(HealthSleepSegment("${session.metadata.id}#$i", kind, stage.startTime.toEpochMilli(), stage.endTime.toEpochMilli(), source, watch))
            }
        }
        return out
    }

    override suspend fun workouts(fromMillis: Long, toMillis: Long): List<HealthEvent> {
        val from = Instant.ofEpochMilli(fromMillis)
        val to = Instant.ofEpochMilli(toMillis)
        return readAll(ExerciseSessionRecord::class, from, to).map { session ->
            val data = LinkedHashMap<String, HealthValue>()
            data["activity"] = HealthValue.Text(activityName(session.exerciseType))
            data["duration_min"] = HealthValue.Number(Math.round(Duration.between(session.startTime, session.endTime).seconds / 60.0 * 10) / 10.0)
            // The session's own totals, from the same merged aggregation as the days.
            runCatching {
                client.aggregate(
                    AggregateRequest(
                        metrics = setOf(
                            ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL, DistanceRecord.DISTANCE_TOTAL,
                            HeartRateRecord.BPM_AVG, HeartRateRecord.BPM_MAX,
                        ),
                        timeRangeFilter = TimeRangeFilter.between(session.startTime, session.endTime),
                    ),
                )
            }.getOrNull()?.let { r ->
                r[ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL]?.inKilocalories?.let { data["energy_kcal"] = HealthValue.Number(it.roundToLong().toDouble()) }
                r[DistanceRecord.DISTANCE_TOTAL]?.inMeters?.takeIf { it > 0 }?.let { data["distance_m"] = HealthValue.Number(it.roundToLong().toDouble()) }
                r[HeartRateRecord.BPM_AVG]?.let { data["avg_heart_rate"] = HealthValue.Number(it.toDouble()) }
                r[HeartRateRecord.BPM_MAX]?.let { data["max_heart_rate"] = HealthValue.Number(it.toDouble()) }
            }
            HealthEvent(
                id = session.metadata.id, kind = HealthEventKind.WORKOUT, metric = "workout",
                startMillis = session.startTime.toEpochMilli(), endMillis = session.endTime.toEpochMilli(),
                data = data, source = origin(session),
            )
        }
    }

    /** Health Connect can't say where its data begins; history then walks to the start of the chosen depth. */
    override suspend fun oldestReading(categories: Set<HealthCategory>): Long? = null

    companion object {
        /** The activity names health_store.py knows, from Health Connect's exercise types (iOS `activityName`). */
        fun activityName(type: Int): String = when (type) {
            ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL -> "running"
            ExerciseSessionRecord.EXERCISE_TYPE_WALKING -> "walking"
            ExerciseSessionRecord.EXERCISE_TYPE_BIKING, ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY -> "cycling"
            ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL, ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_OPEN_WATER -> "swimming"
            ExerciseSessionRecord.EXERCISE_TYPE_HIKING -> "hiking"
            ExerciseSessionRecord.EXERCISE_TYPE_YOGA -> "yoga"
            else -> "other"
        }

        /** The per-category record read permissions for [categories] (excluding history and background). */
        fun categoryReadPermissionsFor(categories: Set<HealthCategory>): Set<String> {
            val types = LinkedHashSet<KClass<out Record>>()
            for (category in categories) {
                if (category == HealthCategory.SLEEP) types.add(SleepSessionRecord::class)
                if (category == HealthCategory.WORKOUTS) types.add(ExerciseSessionRecord::class)
                for (metric in category.metrics) types.addAll(recordTypes(metric))
            }
            return types.map { androidx.health.connect.client.permission.HealthPermission.getReadPermission(it) }.toSet()
        }

        /** True when [permissions] contains at least one category read grant (not just history/background). */
        fun hasAnyCategoryReadPermission(permissions: Set<String>): Boolean = permissions.any {
            it != androidx.health.connect.client.permission.HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY &&
                it != androidx.health.connect.client.permission.HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
        }

        /** The read permissions sharing [categories] needs, plus history and optionally background read access. */
        fun permissionsFor(categories: Set<HealthCategory>, includeBackground: Boolean = false): Set<String> {
            val perms = categoryReadPermissionsFor(categories).toMutableSet()
            // Older than 30 days before the grant needs the history permission.
            perms.add(androidx.health.connect.client.permission.HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY)
            if (includeBackground) perms.add(androidx.health.connect.client.permission.HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)
            return perms
        }

        internal fun readPermission(metric: HealthMetric) =
            androidx.health.connect.client.permission.HealthPermission.getReadPermission(recordTypes(metric).single())

        private fun recordTypes(metric: HealthMetric): List<KClass<out Record>> = when (metric) {
            HealthMetric.STEPS -> listOf(StepsRecord::class)
            HealthMetric.DISTANCE_WALKING_RUNNING -> listOf(DistanceRecord::class)
            HealthMetric.ACTIVE_ENERGY -> listOf(ActiveCaloriesBurnedRecord::class)
            HealthMetric.FLIGHTS_CLIMBED -> listOf(FloorsClimbedRecord::class)
            HealthMetric.HEART_RATE -> listOf(HeartRateRecord::class)
            HealthMetric.RESTING_HEART_RATE -> listOf(RestingHeartRateRecord::class)
            HealthMetric.HEART_RATE_VARIABILITY_RMSSD -> listOf(HeartRateVariabilityRmssdRecord::class)
            HealthMetric.OXYGEN_SATURATION -> listOf(OxygenSaturationRecord::class)
            HealthMetric.RESPIRATORY_RATE -> listOf(RespiratoryRateRecord::class)
            HealthMetric.BLOOD_PRESSURE_SYSTOLIC, HealthMetric.BLOOD_PRESSURE_DIASTOLIC -> listOf(BloodPressureRecord::class)
            HealthMetric.BODY_TEMPERATURE -> listOf(BodyTemperatureRecord::class)
            HealthMetric.BODY_MASS -> listOf(WeightRecord::class)
            HealthMetric.BODY_FAT_PERCENTAGE -> listOf(BodyFatRecord::class)
            HealthMetric.HEIGHT -> listOf(HeightRecord::class)
            HealthMetric.LEAN_BODY_MASS -> listOf(LeanBodyMassRecord::class)
            HealthMetric.VO2_MAX -> listOf(Vo2MaxRecord::class)
            HealthMetric.BASAL_BODY_TEMPERATURE -> listOf(BasalBodyTemperatureRecord::class)
            HealthMetric.BLOOD_GLUCOSE -> listOf(BloodGlucoseRecord::class)
            HealthMetric.DIETARY_ENERGY, HealthMetric.DIETARY_PROTEIN, HealthMetric.DIETARY_CARBOHYDRATES,
            HealthMetric.DIETARY_FAT, HealthMetric.DIETARY_CAFFEINE -> listOf(NutritionRecord::class)
            HealthMetric.DIETARY_WATER -> listOf(HydrationRecord::class)
        }
    }
}
