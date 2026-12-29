package app.conduit.android.health

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/*
 * Health for Hermes, ported from iOS `Conduit/Health/HealthSyncModels.swift` and
 * `HealthSyncBatch.swift`. Android reads Health Connect where iOS reads HealthKit.
 * The wire names, units and JSON shapes are health_store.py's, so the host keeps
 * what an iPhone would send. No Android classes here: testable on the JVM.
 *
 * Health Connect has no equivalent for much of what HealthKit keeps (stand hours,
 * Apple Watch notifications, hearing, mobility scores…). Those metrics are left
 * out, and so are the logged "record" events; the categories still list what
 * Android can send and Settings says so.
 */

/** Settings > Health's groups. The raw values are the wire's `categories`. */
enum class HealthCategory(val wire: String) {
    ACTIVITY("activity"), HEART("heart"), SLEEP("sleep"), WORKOUTS("workouts"), BODY("body"), VITALS("vitals"),
    FITNESS("fitness"), MOBILITY("mobility"), CYCLE("cycle"), SYMPTOMS("symptoms"), HEARING("hearing"),
    NUTRITION("nutrition"), OTHER("other");

    val metrics: List<HealthMetric> get() = HealthMetric.entries.filter { it.category == this }

    /** Whether raw readings exist to share for this category (sleep, workouts, period days and symptoms go as their own events). */
    val hasDetailedReadings: Boolean get() = this != SLEEP && this != WORKOUTS && this != CYCLE && this != SYMPTOMS

    companion object {
        fun fromWire(value: String?): HealthCategory? = entries.firstOrNull { it.wire == value }
    }
}

enum class HealthAggregation { SUM, STATS }

/**
 * The metrics Health Connect can supply. [wire], [unit] and [category] are
 * health_store.py's METRICS entry, as in iOS `HealthMetric`.
 */
enum class HealthMetric(
    val wire: String,
    val unit: String,
    val category: HealthCategory,
    val aggregation: HealthAggregation,
    /** Hourly buckets are worth it where the hour says something. */
    val hasHourlyBuckets: Boolean = false,
) {
    STEPS("steps", "count", HealthCategory.ACTIVITY, HealthAggregation.SUM, true),
    DISTANCE_WALKING_RUNNING("distance_walking_running", "m", HealthCategory.ACTIVITY, HealthAggregation.SUM, true),
    ACTIVE_ENERGY("active_energy", "kcal", HealthCategory.ACTIVITY, HealthAggregation.SUM, true),
    FLIGHTS_CLIMBED("flights_climbed", "count", HealthCategory.ACTIVITY, HealthAggregation.SUM, true),
    HEART_RATE("heart_rate", "count/min", HealthCategory.HEART, HealthAggregation.STATS, true),
    RESTING_HEART_RATE("resting_heart_rate", "count/min", HealthCategory.HEART, HealthAggregation.STATS),
    HEART_RATE_VARIABILITY_RMSSD("heart_rate_variability_rmssd", "ms", HealthCategory.HEART, HealthAggregation.STATS),
    OXYGEN_SATURATION("oxygen_saturation", "%", HealthCategory.VITALS, HealthAggregation.STATS),
    RESPIRATORY_RATE("respiratory_rate", "count/min", HealthCategory.VITALS, HealthAggregation.STATS),
    BLOOD_PRESSURE_SYSTOLIC("blood_pressure_systolic", "mmHg", HealthCategory.VITALS, HealthAggregation.STATS),
    BLOOD_PRESSURE_DIASTOLIC("blood_pressure_diastolic", "mmHg", HealthCategory.VITALS, HealthAggregation.STATS),
    BODY_TEMPERATURE("body_temperature", "degC", HealthCategory.VITALS, HealthAggregation.STATS),
    BODY_MASS("body_mass", "kg", HealthCategory.BODY, HealthAggregation.STATS),
    BODY_FAT_PERCENTAGE("body_fat_percentage", "%", HealthCategory.BODY, HealthAggregation.STATS),
    HEIGHT("height", "m", HealthCategory.BODY, HealthAggregation.STATS),
    LEAN_BODY_MASS("lean_body_mass", "kg", HealthCategory.BODY, HealthAggregation.STATS),
    VO2_MAX("vo2_max", "mL/(kg*min)", HealthCategory.FITNESS, HealthAggregation.STATS),
    BASAL_BODY_TEMPERATURE("basal_body_temperature", "degC", HealthCategory.CYCLE, HealthAggregation.STATS),
    BLOOD_GLUCOSE("blood_glucose", "mg/dL", HealthCategory.OTHER, HealthAggregation.STATS),
    DIETARY_ENERGY("dietary_energy", "kcal", HealthCategory.NUTRITION, HealthAggregation.SUM),
    DIETARY_WATER("dietary_water", "mL", HealthCategory.NUTRITION, HealthAggregation.SUM),
    DIETARY_PROTEIN("dietary_protein", "g", HealthCategory.NUTRITION, HealthAggregation.SUM),
    DIETARY_CARBOHYDRATES("dietary_carbohydrates", "g", HealthCategory.NUTRITION, HealthAggregation.SUM),
    DIETARY_FAT("dietary_fat", "g", HealthCategory.NUTRITION, HealthAggregation.SUM),
    DIETARY_CAFFEINE("dietary_caffeine", "mg", HealthCategory.NUTRITION, HealthAggregation.SUM);

    companion object {
        /** What every plugin with health sync keeps: a host whose status lists no metrics (before 0.208.0) gets only these. */
        val keptByEveryHost: Set<HealthMetric> = setOf(
            STEPS, DISTANCE_WALKING_RUNNING, ACTIVE_ENERGY, FLIGHTS_CLIMBED, HEART_RATE, RESTING_HEART_RATE,
            OXYGEN_SATURATION, RESPIRATORY_RATE, BLOOD_PRESSURE_SYSTOLIC, BLOOD_PRESSURE_DIASTOLIC, BODY_MASS,
            BODY_FAT_PERCENTAGE, HEIGHT, VO2_MAX,
        )
    }
}

enum class HealthGrain(val wire: String) { HOUR("hour"), DAY("day"), NIGHT("night") }

sealed interface HealthValue {
    data class Number(val value: Double) : HealthValue
    data class Text(val value: String) : HealthValue

    val json: JsonElement
        get() = when (this) {
            is Number -> JsonPrimitive(value)
            is Text -> JsonPrimitive(value)
        }
}

/** One hourly, daily or nightly value. Sums carry [sum]; discrete metrics carry min/avg/max; a night carries [data]. */
data class HealthBucket(
    val startMillis: Long,
    val endMillis: Long,
    val sum: Double? = null,
    val min: Double? = null,
    val avg: Double? = null,
    val max: Double? = null,
    /** A night: the morning it ended (local date). */
    val date: String? = null,
    val data: Map<String, HealthValue> = emptyMap(),
    val source: String? = null,
)

/** A whole range the phone recomputed for one metric and grain. The host drops what it had in [from, to) and keeps these. */
data class HealthWindow(
    val metric: String,
    val grain: HealthGrain,
    val unit: String,
    val fromMillis: Long,
    val toMillis: Long,
    val buckets: List<HealthBucket>,
)

enum class HealthEventKind(val wire: String) { WORKOUT("workout"), SLEEP("sleep"), SAMPLE("sample") }

data class HealthEvent(
    val id: String,
    val kind: HealthEventKind,
    val metric: String,
    val startMillis: Long,
    val endMillis: Long,
    val value: Double? = null,
    val unit: String? = null,
    val data: Map<String, HealthValue> = emptyMap(),
    val source: String? = null,
) {
    /** Whether the host keeps this one: a reading that ends before it starts or runs for weeks stays on the phone. */
    val fitsHost: Boolean get() = endMillis >= startMillis && endMillis - startMillis <= HealthSyncLimits.LONGEST_EVENT_MS
}

object HealthSyncLimits {
    /** Recent days are recomputed on every pass: a watch often syncs late. */
    const val RECOMPUTED_DAYS = 3

    /** Items per sealed batch: well under the host's 6,000. */
    const val MAX_ITEMS_PER_BATCH = 2_000

    /** A batch's JSON before sealing; a bigger part is halved. */
    const val MAX_BATCH_BYTES = 2 * 1024 * 1024
    const val BACKFILL_CHUNK_DAYS = 30

    /** The host refuses times before this (health_store.py's EARLIEST): 2000-01-01. */
    const val HOST_EARLIEST_MS = 946_684_800_000L

    /** The longest workout, sleep stage or reading the host keeps (iOS `longestEvent`: 7 days). */
    const val LONGEST_EVENT_MS = 7L * 24 * 3600 * 1000
}

/** How far back sharing reaches. */
enum class HealthHistoryDepth(val wire: String, val days: Int?) {
    DAYS_30("days30", 30), DAYS_90("days90", 90), YEAR("year", 365), ALL("all", null);

    companion object {
        val DEFAULT = DAYS_30
        fun fromWire(value: String?): HealthHistoryDepth? = entries.firstOrNull { it.wire == value }
    }
}

/** ISO 8601 with the local offset, so "the 13th" stays the user's 13th on the host. */
class HealthDateFormat(val zone: ZoneId) {
    private val iso = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX").withZone(zone)
    private val dayFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(zone)

    fun string(millis: Long): String = iso.format(Instant.ofEpochMilli(millis))
    fun day(millis: Long): String = dayFormat.format(Instant.ofEpochMilli(millis))
}

/** What a health upload carries; the JSON shape is health_store.py's. */
data class HealthBatch(
    val batchId: String = java.util.UUID.randomUUID().toString().replace("-", "").lowercase(),
    val computedAtMillis: Long,
    val deviceName: String,
    val zone: ZoneId,
    val categories: List<HealthCategory>,
    val detailed: List<HealthCategory> = emptyList(),
    /** The live voice modes the user lets read health on a call; every upload carries it, an empty list takes it back. */
    val voiceReaders: List<String> = emptyList(),
    val otherProfiles: Boolean = false,
    val windows: List<HealthWindow> = emptyList(),
    val events: List<HealthEvent> = emptyList(),
    val deleted: List<String> = emptyList(),
) {
    val itemCount: Int get() = windows.sumOf { it.buckets.size } + events.size + deleted.size
    val isEmpty: Boolean get() = windows.isEmpty() && events.isEmpty() && deleted.isEmpty()

    fun toJson(): JsonObject {
        val format = HealthDateFormat(zone)
        return JsonObject(
            mapOf(
                "batch_id" to JsonPrimitive(batchId),
                "computed_at" to JsonPrimitive(format.string(computedAtMillis)),
                "device" to JsonObject(mapOf("name" to JsonPrimitive(deviceName), "time_zone" to JsonPrimitive(zone.id))),
                "categories" to JsonArray(categories.map { it.wire }.sorted().map { JsonPrimitive(it) }),
                "detailed" to JsonArray(detailed.map { it.wire }.sorted().map { JsonPrimitive(it) }),
                "voice_readers" to JsonArray(voiceReaders.map { JsonPrimitive(it) }),
                "other_profiles" to JsonPrimitive(otherProfiles),
                "windows" to JsonArray(windows.map { windowJson(it, format) }),
                "events" to JsonArray(events.map { eventJson(it, format) }),
                "deleted" to JsonArray(deleted.map { JsonPrimitive(it) }),
            ),
        )
    }

    fun plaintext(): ByteArray = toJson().toString().toByteArray(Charsets.UTF_8)

    /** Splits into batches the host takes, keeping each window whole (a window replaces its range on the host). */
    fun split(limit: Int = HealthSyncLimits.MAX_ITEMS_PER_BATCH): List<HealthBatch> {
        val batches = ArrayList<HealthBatch>()
        var current = emptyCopy()
        fun weight(b: HealthBatch) = b.windows.sumOf { maxOf(1, it.buckets.size) } + b.events.size + b.deleted.size
        fun flush() {
            if (!current.isEmpty) batches.add(current)
            current = emptyCopy()
        }
        for (window in windows) {
            if (weight(current) + maxOf(1, window.buckets.size) > limit) flush()
            current = current.copy(windows = current.windows + window)
        }
        for (event in events) {
            if (weight(current) + 1 > limit) flush()
            current = current.copy(events = current.events + event)
        }
        for (id in deleted) {
            if (weight(current) + 1 > limit) flush()
            current = current.copy(deleted = current.deleted + id)
        }
        flush()
        return batches
    }

    /** About half its items each, windows kept whole. */
    fun halves(): List<HealthBatch> {
        val weight = windows.sumOf { maxOf(1, it.buckets.size) } + events.size + deleted.size
        return split(maxOf(1, (weight + 1) / 2))
    }

    private fun emptyCopy(): HealthBatch = copy(batchId = java.util.UUID.randomUUID().toString().replace("-", ""), windows = emptyList(), events = emptyList(), deleted = emptyList())

    /** A window's place on the host (metric, grain and range) and what it carries, for skipping a window the host already has. */
    fun windowPrints(): List<Pair<String, String>> {
        val format = HealthDateFormat(zone)
        val scope = "$deviceName|${zone.id}|${categories.map { it.wire }.sorted()}|${detailed.map { it.wire }.sorted()}"
        return windows.map { w ->
            val key = "${w.metric}|${w.grain.wire}|${format.string(w.fromMillis)}|${format.string(w.toMillis)}"
            val text = scope + windowJson(w, format).toString()
            key to Integer.toHexString(text.hashCode()) + "-" + text.length
        }
    }

    companion object {
        private fun windowJson(w: HealthWindow, f: HealthDateFormat): JsonObject = JsonObject(
            mapOf(
                "metric" to JsonPrimitive(w.metric),
                "grain" to JsonPrimitive(w.grain.wire),
                "unit" to JsonPrimitive(w.unit),
                "from" to JsonPrimitive(f.string(w.fromMillis)),
                "to" to JsonPrimitive(f.string(w.toMillis)),
                "buckets" to JsonArray(
                    w.buckets.map { b ->
                        val out = LinkedHashMap<String, JsonElement>()
                        out["start"] = JsonPrimitive(f.string(b.startMillis))
                        out["end"] = JsonPrimitive(f.string(b.endMillis))
                        b.sum?.let { out["sum"] = JsonPrimitive(it) }
                        b.min?.let { out["min"] = JsonPrimitive(it) }
                        b.avg?.let { out["avg"] = JsonPrimitive(it) }
                        b.max?.let { out["max"] = JsonPrimitive(it) }
                        b.date?.let { out["date"] = JsonPrimitive(it) }
                        b.source?.let { out["source"] = JsonPrimitive(it.take(120)) }
                        if (b.data.isNotEmpty()) out["data"] = JsonObject(b.data.mapValues { it.value.json })
                        JsonObject(out)
                    },
                ),
            ),
        )

        private fun eventJson(e: HealthEvent, f: HealthDateFormat): JsonObject {
            val out = LinkedHashMap<String, JsonElement>()
            out["id"] = JsonPrimitive(e.id)
            out["kind"] = JsonPrimitive(e.kind.wire)
            out["metric"] = JsonPrimitive(e.metric)
            out["start"] = JsonPrimitive(f.string(e.startMillis))
            out["end"] = JsonPrimitive(f.string(e.endMillis))
            e.value?.let { out["value"] = JsonPrimitive(it) }
            e.unit?.let { out["unit"] = JsonPrimitive(it) }
            e.source?.let { out["source"] = JsonPrimitive(it.take(120)) }
            if (e.data.isNotEmpty()) out["data"] = JsonObject(e.data.mapValues { it.value.json })
            return JsonObject(out)
        }
    }
}

// region Sleep

enum class HealthSleepStage(val wire: String) {
    IN_BED("in_bed"), ASLEEP("asleep"), CORE("core"), DEEP("deep"), REM("rem"), AWAKE("awake");

    val isAsleep: Boolean get() = this == ASLEEP || this == CORE || this == DEEP || this == REM
}

/** One sleep stage segment as Health Connect gave it. */
data class HealthSleepSegment(
    val id: String,
    val stage: HealthSleepStage,
    val startMillis: Long,
    val endMillis: Long,
    /** The app that recorded it. */
    val source: String,
    /** Recorded by a watch (Health Connect names the device type). Chosen first on a night. */
    val fromWatch: Boolean = false,
)

/**
 * The nightly summary rule (iOS `HealthSleepNights`): a night runs noon to noon
 * and is named by the morning it ends. Apps overlap, so one source is chosen per
 * night: a watch first, otherwise the source with the most time asleep (in bed
 * when nothing says asleep). Fixed and deterministic.
 */
object HealthSleepNights {
    /** The local start of the day for [millis]. */
    private fun startOfDay(millis: Long, zone: ZoneId): ZonedDateTime =
        Instant.ofEpochMilli(millis).atZone(zone).toLocalDate().atStartOfDay(zone)

    /** The morning (start of day, millis) the night containing [millis] ends. */
    fun nightEnding(millis: Long, zone: ZoneId): Long {
        val day = startOfDay(millis, zone)
        val noon = day.plusHours(12)
        val at = Instant.ofEpochMilli(millis).atZone(zone)
        return (if (at.isBefore(noon)) day else day.plusDays(1)).toInstant().toEpochMilli()
    }

    /** The window for the nights whose mornings fall in [firstMorning, endMorning): noon before the first to noon before the end. */
    fun window(firstMorningMillis: Long, endMorningMillis: Long, zone: ZoneId): Pair<Long, Long> {
        val from = startOfDay(firstMorningMillis, zone).minusHours(12).toInstant().toEpochMilli()
        val to = startOfDay(endMorningMillis, zone).minusHours(12).toInstant().toEpochMilli()
        return from to to
    }

    fun summaries(segments: List<HealthSleepSegment>, zone: ZoneId): List<HealthBucket> {
        val format = HealthDateFormat(zone)
        val byNight = segments.groupBy { nightEnding(it.startMillis, zone) }
        return byNight.keys.sorted().mapNotNull { morning ->
            val chosen = chosenSource(byNight.getValue(morning)) ?: return@mapNotNull null
            val night = chosen.second.sortedBy { it.startMillis }
            val first = night.first()
            val last = night.maxByOrNull { it.endMillis }!!
            fun minutes(stages: Set<HealthSleepStage>): Double =
                Math.round(night.filter { it.stage in stages }.sumOf { (it.endMillis - it.startMillis) / 1000.0 } / 60).toDouble()
            val asleep = minutes(setOf(HealthSleepStage.ASLEEP, HealthSleepStage.CORE, HealthSleepStage.DEEP, HealthSleepStage.REM))
            val explicitInBed = minutes(setOf(HealthSleepStage.IN_BED))
            val data = LinkedHashMap<String, HealthValue>()
            data["asleep"] = HealthValue.Number(asleep)
            data["in_bed"] = HealthValue.Number(
                if (explicitInBed > 0) explicitInBed else Math.round((last.endMillis - first.startMillis) / 1000.0 / 60).toDouble(),
            )
            data["awake"] = HealthValue.Number(minutes(setOf(HealthSleepStage.AWAKE)))
            data["wake_count"] = HealthValue.Number(night.count { it.stage == HealthSleepStage.AWAKE }.toDouble())
            data["bedtime"] = HealthValue.Text(format.string(first.startMillis))
            data["wake_time"] = HealthValue.Text(format.string(last.endMillis))
            if (night.any { it.stage == HealthSleepStage.CORE || it.stage == HealthSleepStage.DEEP || it.stage == HealthSleepStage.REM }) {
                data["core"] = HealthValue.Number(minutes(setOf(HealthSleepStage.CORE)))
                data["deep"] = HealthValue.Number(minutes(setOf(HealthSleepStage.DEEP)))
                data["rem"] = HealthValue.Number(minutes(setOf(HealthSleepStage.REM)))
            }
            val unspecified = minutes(setOf(HealthSleepStage.ASLEEP))
            if (unspecified > 0) data["unspecified"] = HealthValue.Number(unspecified)
            HealthBucket(first.startMillis, last.endMillis, date = format.day(morning), data = data, source = chosen.first)
        }
    }

    private fun chosenSource(segments: List<HealthSleepSegment>): Pair<String, List<HealthSleepSegment>>? {
        val bySource = segments.groupBy { it.source }
        fun score(group: List<HealthSleepSegment>): Triple<Int, Double, Double> {
            val asleep = group.filter { it.stage.isAsleep }.sumOf { (it.endMillis - it.startMillis) / 1000.0 }
            val total = group.sumOf { (it.endMillis - it.startMillis) / 1000.0 }
            return Triple(if (group.any { it.fromWatch }) 1 else 0, asleep, total)
        }
        // Ties fall back to the name, so the same data always picks the same source.
        val best = bySource.entries.maxWithOrNull { a, b ->
            val l = score(a.value)
            val r = score(b.value)
            when {
                l.first != r.first -> l.first.compareTo(r.first)
                l.second != r.second -> l.second.compareTo(r.second)
                l.third != r.third -> l.third.compareTo(r.third)
                else -> b.key.compareTo(a.key)
            }
        } ?: return null
        return best.key to best.value
    }
}

// endregion

/** Day arithmetic shared by the sync pass and the Health Connect source. */
object HealthDays {
    fun startOfDay(millis: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(millis).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()

    fun addDays(millis: Long, days: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(millis).atZone(zone).plusDays(days).toInstant().toEpochMilli()

    fun addHours(millis: Long, hours: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(millis).atZone(zone).plusHours(hours).toInstant().toEpochMilli()

    @Suppress("unused")
    fun weekday(millis: Long, zone: ZoneId): DayOfWeek = Instant.ofEpochMilli(millis).atZone(zone).dayOfWeek
}
