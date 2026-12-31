package app.conduit.android.launch

import android.app.Activity
import android.content.ActivityNotFoundException
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SleepSessionRecord
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.health.HealthBucket
import app.conduit.android.health.HealthConnectSource
import app.conduit.android.health.HealthDateFormat
import app.conduit.android.health.HealthEvent
import app.conduit.android.health.HealthGrain
import app.conduit.android.health.HealthMetric
import app.conduit.android.health.HealthSleepNights
import app.conduit.android.health.HealthSleepSegment
import app.conduit.android.health.HealthSyncLimits
import app.conduit.android.health.HealthValue
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Health Connect for one open mini app: `hermes.device.healthRead(options)`
 * gives the data types the user allows in Health Connect, for the dates
 * asked, using the same reads and units as Conduit's own health sharing
 * ([HealthConnectSource], [HealthSyncLimits]). Reading data older than 30 days
 * and reading while the app isn't on screen are their own yeses in Conduit
 * ([MiniAppFeature.HEALTH_HISTORY], [MiniAppFeature.HEALTH_BACKGROUND]), and
 * Health Connect's own permission screen asks for each data type.
 */
internal class MiniAppHealth(
    private val activity: Activity,
    private val backend: Backend,
    private val inFront: () -> Boolean,
    /** Conduit's own question for an extra yes a read needs, or the reason it can't now. */
    private val gate: suspend (MiniAppFeature) -> String?,
    /** Whether a yes still stands when the answer is ready to go back, or why not; asks nothing. */
    private val lateRefusal: (MiniAppFeature) -> String? = { null },
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Data types a page can ask for: every metric Conduit reads, plus sleep and workouts. */
    val types: List<String> = HealthMetric.entries.map { it.wire } + listOf(SLEEP, WORKOUTS)

    /** What Health Connect's reads are called from; replaceable in tests. */
    interface Backend {
        suspend fun granted(): Set<String>

        /** Opens Health Connect's permission screen for [permissions] and gives what this app may read afterwards. */
        suspend fun ask(permissions: Set<String>): Set<String>
        suspend fun buckets(metric: HealthMetric, grain: HealthGrain, fromMillis: Long, toMillis: Long, zone: ZoneId): List<HealthBucket>
        suspend fun sleep(fromMillis: Long, toMillis: Long): List<HealthSleepSegment>
        suspend fun workouts(fromMillis: Long, toMillis: Long): List<HealthEvent>

        /** Adds [records] to Health Connect and gives how many it took. Throws [PhoneException] when Health Connect turns them down. */
        suspend fun insert(records: List<Record>): Int

        /** Health Connect's permission screen closed. */
        fun onScreenClosed() {}
    }

    /**
     * `healthRead({ types, from, to, grain, background })`: the buckets, nights and
     * workouts of the types Health Connect allows, and the types it didn't in
     * `refused`. Throws [PhoneException] with a sentence the page can show.
     */
    suspend fun read(options: JSONObject): JSONObject {
        val zone = ZoneId.systemDefault()
        fun text(key: String): String = (options.opt(key) as? String)?.trim().orEmpty()
        val at = now()
        val to = if (text("to").isEmpty()) at else parseTime(text("to"), endOfDay = true, zone)
            ?: throw PhoneException(tr("Use a date like 2026-12-01 or a time like 2026-12-01T08:00:00Z"))
        val from = if (text("from").isEmpty()) to - DAY_MS * DEFAULT_DAYS else parseTime(text("from"), endOfDay = false, zone)
            ?: throw PhoneException(tr("Use a date like 2026-12-01 or a time like 2026-12-01T08:00:00Z"))
        if (from >= to) throw PhoneException(tr("The end is not after the start"))
        if (from < HealthSyncLimits.HOST_EARLIEST_MS) throw PhoneException(tr("Health data before 2000 can't be read"))
        if (to - from > DAY_MS * MAX_DAYS) throw PhoneException(tr("Ask for up to a year at a time"))
        val grain = when (text("grain").lowercase()) {
            "", "day" -> HealthGrain.DAY
            "hour" -> HealthGrain.HOUR
            else -> throw PhoneException(tr("Use grain day or hour"))
        }
        if (grain == HealthGrain.HOUR && to - from > DAY_MS * MAX_HOURLY_DAYS) throw PhoneException(tr("Hourly data goes up to a month at a time. Ask for days instead."))
        val asked = (options.opt("types") as? JSONArray)?.let { array -> List(array.length()) { array.optString(it).trim() }.filter { it.isNotEmpty() } }
            .orEmpty().ifEmpty { types }
        val wanted = asked.distinct().map { type ->
            if (type !in types) throw PhoneException(trf("There is no health data called “%s”", type))
            type
        }

        val history = from < at - DAY_MS * HISTORY_DAYS
        val background = options.optBoolean("background", false) || !inFront()
        if (history) gate(MiniAppFeature.HEALTH_HISTORY)?.let { throw PhoneException(it) }
        if (background) gate(MiniAppFeature.HEALTH_BACKGROUND)?.let { throw PhoneException(it) }

        val needed = wanted.mapTo(LinkedHashSet()) { permission(it) }
        if (history) needed += HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY
        if (background) needed += HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
        var have = backend.granted()
        if (needed.any { it !in have }) have = backend.ask(needed - have)
        val allowed = wanted.filter { permission(it) in have }
        if (allowed.isEmpty()) throw PhoneException(tr("Health Connect didn't allow any of that. You can change it in Health Connect."))

        val format = HealthDateFormat(zone)
        val results = JSONObject()
        for (type in allowed) {
            when (type) {
                SLEEP -> results.put(SLEEP, JSONObject().put("nights", nights(fromHealthConnect { backend.sleep(from, to) }, zone, format)))
                WORKOUTS -> results.put(WORKOUTS, workouts(fromHealthConnect { backend.workouts(from, to) }, format))
                else -> {
                    val metric = HealthMetric.entries.first { it.wire == type }
                    val buckets = fromHealthConnect { backend.buckets(metric, grain, from, to, zone) }
                    results.put(
                        type,
                        JSONObject().put("unit", metric.unit).put("grain", grain.wire).put("buckets", buckets(buckets, format)),
                    )
                }
            }
        }
        // The app may have left the screen, or a yes been taken back, while Health Connect was reading.
        lateRefusal(MiniAppFeature.HEALTH_READ)?.let { throw PhoneException(it) }
        if (history) lateRefusal(MiniAppFeature.HEALTH_HISTORY)?.let { throw PhoneException(it) }
        if (background || !inFront()) lateRefusal(MiniAppFeature.HEALTH_BACKGROUND)?.let { throw PhoneException(it) }
        val answer = JSONObject()
            .put("zone", zone.id)
            .put("from", format.string(from))
            .put("to", format.string(to))
            .put("types", results)
            .put("refused", JSONArray(wanted - allowed.toSet()))
        if (answer.toString().length > MAX_ANSWER_CHARS) throw PhoneException(tr("That's a lot of health data at once. Ask for a shorter time."))
        return answer
    }

    /** Asks Health Connect for [permissions] outside a read; Android 16 needs this for the heart-rate sensor. */
    suspend fun askReading(permissions: Set<String>): Set<String> = backend.ask(permissions)

    /**
     * `healthWrite({ records: [...] })`: adds the records Health Connect allows and lists
     * the record types it didn't in `refused`. A write needs the app on screen, its
     * own yes ([MiniAppFeature.HEALTH_WRITE]) and Health Connect's permission per
     * record type. Throws [PhoneException] with a sentence the page can show.
     */
    suspend fun write(options: JSONObject): JSONObject {
        val list = options.optJSONArray("records") ?: throw PhoneException(tr("Send the records as an array in records"))
        if (list.length() > MAX_RECORDS) throw PhoneException(trf("Add up to %s records at a time", MAX_RECORDS))
        val zone = ZoneId.systemDefault()
        val built = try {
            List(list.length()) { i ->
                val one = list.optJSONObject(i) ?: throw PhoneException(tr("Each record is an object with a type"))
                val type = (one.opt("type") as? String)?.trim().orEmpty()
                type to MiniAppHealthWrite.record(one, zone)
            }
        } catch (e: PhoneException) {
            throw e
        } catch (e: Exception) {
            // Health Connect's own record constructors refuse values out of their range.
            throw PhoneException(tr("Health Connect didn't take those records. Check the times and values."))
        }
        if (built.isEmpty()) return JSONObject().put("written", 0).put("refused", JSONArray())
        val wanted = built.mapTo(LinkedHashSet()) { MiniAppHealthWrite.permission(it.first) }
        var have = backend.granted()
        if (wanted.any { it !in have }) have = backend.ask(wanted - have)
        val allowed = built.filter { MiniAppHealthWrite.permission(it.first) in have }
        val refused = built.map { it.first }.distinct().filter { MiniAppHealthWrite.permission(it) !in have }
        if (allowed.isEmpty()) throw PhoneException(tr("Health Connect didn't allow any of that. You can change it in Health Connect."))
        // The app may have left the screen, or the yes been taken back, while Health Connect's screen was open.
        lateRefusal(MiniAppFeature.HEALTH_WRITE)?.let { throw PhoneException(it) }
        if (!inFront()) throw PhoneException(tr("Open the app, then try again"))
        val written = backend.insert(allowed.map { it.second })
        return JSONObject().put("written", written).put("refused", JSONArray(refused))
    }

    /**
     * A Health Connect read: a permission taken back mid-read ([SecurityException]) or a
     * service that stopped ([Exception]) becomes a sentence the page can show. Cancellation
     * passes through.
     */
    private suspend fun <T> fromHealthConnect(get: suspend () -> T): T = try {
        get()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: PhoneException) {
        throw e
    } catch (e: SecurityException) {
        throw PhoneException(tr("Health Connect didn't allow that any more. You can change it in Health Connect."))
    } catch (e: Exception) {
        throw PhoneException(tr("Health Connect couldn't read that just now. Try again."))
    }

    private fun buckets(buckets: List<HealthBucket>, format: HealthDateFormat): JSONArray = JSONArray().apply {
        for (b in buckets) {
            val out = JSONObject().put("start", format.string(b.startMillis)).put("end", format.string(b.endMillis))
            b.sum?.let { out.put("sum", it) }
            b.min?.let { out.put("min", it) }
            b.avg?.let { out.put("avg", it) }
            b.max?.let { out.put("max", it) }
            b.source?.let { out.put("source", it) }
            put(out)
        }
    }

    /** Each night as Conduit's own sleep summary: asleep, in bed, awake and the stage minutes. */
    private fun nights(segments: List<HealthSleepSegment>, zone: ZoneId, format: HealthDateFormat): JSONArray = JSONArray().apply {
        for (night in HealthSleepNights.summaries(segments, zone)) {
            val out = JSONObject()
                .put("date", night.date ?: JSONObject.NULL)
                .put("start", format.string(night.startMillis))
                .put("end", format.string(night.endMillis))
                .put("source", night.source ?: JSONObject.NULL)
            val data = JSONObject()
            for ((key, value) in night.data) data.put(key, when (value) { is HealthValue.Number -> value.value; is HealthValue.Text -> value.value })
            put(out.put("data", data))
        }
    }

    private fun workouts(events: List<HealthEvent>, format: HealthDateFormat): JSONArray = JSONArray().apply {
        for (event in events) {
            val out = JSONObject()
                .put("start", format.string(event.startMillis))
                .put("end", format.string(event.endMillis))
                .put("source", event.source ?: JSONObject.NULL)
            for ((key, value) in event.data) out.put(key, when (value) { is HealthValue.Number -> value.value; is HealthValue.Text -> value.value })
            put(out)
        }
    }

    companion object {
        /** A date (`YYYY-MM-DD`, the whole local day) or a time with an offset or `Z`; null when it isn't one. */
        internal fun parseTime(text: String, endOfDay: Boolean, zone: ZoneId): Long? {
            if (DATE.matches(text)) {
                val day = runCatching { LocalDate.parse(text) }.getOrNull() ?: return null
                return (if (endOfDay) day.plusDays(1) else day).atStartOfDay(zone).toInstant().toEpochMilli()
            }
            return runCatching { OffsetDateTime.parse(text).toInstant() }.getOrNull()?.toEpochMilli()
                ?: runCatching { Instant.parse(text).toEpochMilli() }.getOrNull()
        }

        const val SLEEP = "sleep"
        const val WORKOUTS = "workouts"
        private val DATE = Regex("""\d{4}-\d{2}-\d{2}""")
        private const val DAY_MS = 24L * 60 * 60 * 1000
        private const val DEFAULT_DAYS = 7L
        private const val MAX_DAYS = 366L
        private const val MAX_HOURLY_DAYS = 31L
        private const val HISTORY_DAYS = 30L

        /** The most a read may give back: larger answers go as a shorter range. */
        private const val MAX_ANSWER_CHARS = 1_000_000

        /** The most one write may add at a time. */
        const val MAX_RECORDS = 100

        /** Health Connect's read permission for one of [MiniAppHealth.types]. */
        internal fun permission(type: String): String = when (type) {
            SLEEP -> HealthPermission.getReadPermission(SleepSessionRecord::class)
            WORKOUTS -> HealthPermission.getReadPermission(ExerciseSessionRecord::class)
            else -> HealthMetric.entries.first { it.wire == type }.let { HealthConnectSource.readPermission(it) }
        }
    }
}

/** Health Connect itself, through the same client and source Conduit's own health sharing uses. */
internal class HealthConnectBackend(private val activity: Activity) : MiniAppHealth.Backend {
    private val client: HealthConnectClient by lazy { HealthConnectClient.getOrCreate(activity) }
    private val source: HealthConnectSource by lazy { HealthConnectSource(activity) }
    private var opened: CancellableContinuation<Unit>? = null

    override suspend fun granted(): Set<String> = withContext(Dispatchers.IO) {
        runCatching { client.permissionController.getGrantedPermissions() }.getOrDefault(emptySet())
    }

    override suspend fun ask(permissions: Set<String>): Set<String> {
        if (opened == null) {
            val intent = runCatching {
                PermissionController.createRequestPermissionResultContract().createIntent(activity, permissions)
            }.getOrNull()
            if (intent != null) {
                suspendCancellableCoroutine { answer ->
                    opened = answer
                    answer.invokeOnCancellation { opened = null }
                    try {
                        activity.startActivityForResult(intent, REQUEST_HEALTH)
                    } catch (_: ActivityNotFoundException) {
                        opened = null
                        answer.resume(Unit)
                    }
                }
            }
        }
        return granted()
    }

    override fun onScreenClosed() {
        opened?.takeIf { it.isActive }?.resume(Unit)
        opened = null
    }

    override suspend fun buckets(metric: HealthMetric, grain: HealthGrain, fromMillis: Long, toMillis: Long, zone: ZoneId): List<HealthBucket> =
        withContext(Dispatchers.IO) { source.buckets(metric, grain, fromMillis, toMillis, zone) }

    override suspend fun sleep(fromMillis: Long, toMillis: Long): List<HealthSleepSegment> =
        withContext(Dispatchers.IO) { source.sleepSegments(fromMillis, toMillis) }

    override suspend fun workouts(fromMillis: Long, toMillis: Long): List<HealthEvent> =
        withContext(Dispatchers.IO) { source.workouts(fromMillis, toMillis) }

    override suspend fun insert(records: List<Record>): Int = withContext(Dispatchers.IO) {
        try {
            client.insertRecords(records).recordIdsList.size
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SecurityException) {
            throw PhoneException(tr("Health Connect didn't allow those records. You can change it in Health Connect."))
        } catch (e: Exception) {
            throw PhoneException(tr("Health Connect didn't take those records. Check the times and values."))
        }
    }

    companion object {
        const val REQUEST_HEALTH = 7
    }
}
