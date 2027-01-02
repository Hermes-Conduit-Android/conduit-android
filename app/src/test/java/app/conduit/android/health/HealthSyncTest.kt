package app.conduit.android.health

import app.conduit.android.location.HealthCrypto
import app.conduit.android.location.HostCall
import app.conduit.android.location.LocationBinding
import app.conduit.android.location.SealedKeyStore
import app.conduit.android.location.SealingScheme
import app.conduit.android.location.SyncPause
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.push.NotificationE2E
import com.google.crypto.tink.subtle.Hkdf
import com.google.crypto.tink.subtle.X25519
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

private const val H = 3_600_000L

internal class HealthHost(val metrics: List<String>? = null) {
    val hostPrivate = X25519.generatePrivateKey()
    val hostPublic = X25519.publicFromPrivate(hostPrivate)
    var key: SealingScheme.SessionKey? = null
    var generation = "g1"
    val batches = ArrayList<JsonObject>()
    val paths = ArrayList<String>()
    var ingestError: DashboardHttpException? = null
    /** Uploads answered with 429 before the next one is taken. */
    var busyAnswers = 0
    /** The batch id of each upload, refused ones too. */
    val offered = ArrayList<String>()

    val call = HostCall { method, path, query, body ->
        paths.add("$method ${path.substringAfterLast("/health")}")
        when {
            path.endsWith("/status") -> JsonObject(
                buildMap {
                    put("generation", JsonPrimitive(generation))
                    key?.let { put("device", JsonObject(mapOf("kid" to JsonPrimitive(it.kid)))) }
                    metrics?.let { m -> put("metrics", JsonArray(m.map { JsonPrimitive(it) })) }
                },
            )
            path.endsWith("/key") -> {
                val devicePublic = NotificationE2E.base64UrlDecoded(body!!["public_key"]!!.jsonPrimitive.content)!!
                val deviceId = body["device_id"]!!.jsonPrimitive.content
                val kid = HealthCrypto.scheme.keyId(devicePublic, hostPublic)
                val shared = X25519.computeSharedSecret(hostPrivate, devicePublic)
                val info = "conduit-health-v1 ingest device-to-host".toByteArray() + "\n$deviceId\n".toByteArray() + devicePublic + hostPublic
                key = SealingScheme.SessionKey(kid, Hkdf.computeHkdf("HmacSha256", shared, "conduit-health-v1".toByteArray(), info, 32), deviceId)
                JsonObject(mapOf("host_public_key" to JsonPrimitive(NotificationE2E.base64Url(hostPublic)), "kid" to JsonPrimitive(kid), "generation" to JsonPrimitive(generation)))
            }
            path.endsWith("/ingest") -> {
                ingestError?.let { throw it }
                offered += body!!["batch_id"]!!.jsonPrimitive.content
                if (busyAnswers-- > 0) throw DashboardHttpException(429, "Too many health uploads; try again shortly")
                val plain = HealthCrypto.scheme.open(body, key!!) ?: throw DashboardHttpException(409, "bad_seal")
                batches.add(Json.parseToJsonElement(plain.toString(Charsets.UTF_8)).jsonObject)
                JsonObject(mapOf("ok" to JsonPrimitive(true)))
            }
            path.endsWith("/wipe") -> JsonObject(emptyMap())
            else -> JsonObject(emptyMap())
        }
    }
}

internal class Keys : SealedKeyStore {
    var key: SealingScheme.SessionKey? = null
    override fun load() = key
    override fun save(key: SealingScheme.SessionKey): Boolean { this.key = key; return true }
    override fun clear() { key = null }
}

internal class FakeSource : HealthDataSource {
    var sum: Double? = 10.0
    var oldest: Long? = null
    val bucketCalls = ArrayList<Triple<String, String, Pair<Long, Long>>>()
    var segments = emptyList<HealthSleepSegment>()
    var workouts = emptyList<HealthEvent>()
    var deniedMetrics: Set<HealthMetric> = emptySet()
    var denyWorkouts = false
    var denyBeforeMillis: Long? = null
    var onRead: (() -> Unit)? = null
    val apps = ArrayList<String>()
    override suspend fun appTotal(metric: HealthMetric, dayMillis: Long, zone: ZoneId, app: String): Double? {
        onRead?.invoke()
        apps.add(app)
        if (metric in deniedMetrics) throw SecurityException("denied")
        return sum
    }
    /** Health Connect's read quota: the reads left before its client throws; null for no quota. */
    var readsLeft: Int? = null
    var quotaError: Exception = IllegalStateException("API call quota exceeded")
    /** One bucket for each hour or day, as a watch worn all the time gives; nothing before this time. */
    var wornSinceMillis: Long? = null
    override suspend fun buckets(metric: HealthMetric, grain: HealthGrain, fromMillis: Long, toMillis: Long, zone: ZoneId): List<HealthBucket> {
        onRead?.invoke()
        if (metric in deniedMetrics || (denyBeforeMillis != null && fromMillis < denyBeforeMillis!!)) throw SecurityException("denied")
        readsLeft?.let { if (it == 0) throw quotaError; readsLeft = it - 1 }
        bucketCalls.add(Triple(metric.wire, grain.wire, fromMillis to toMillis))
        wornSinceMillis?.let { since ->
            val step = if (grain == HealthGrain.HOUR) H else 24 * H
            return (fromMillis until toMillis step step).filter { it >= since }.map { HealthBucket(it, it + step, sum = 1234.5) }
        }
        if (sum == null && metric.aggregation == HealthAggregation.SUM) return emptyList()
        return listOf(HealthBucket(fromMillis, fromMillis + H, sum = if (metric.aggregation == HealthAggregation.SUM) sum else null, avg = if (metric.aggregation == HealthAggregation.STATS) 60.0 else null))
    }
    override suspend fun sleepSegments(fromMillis: Long, toMillis: Long): List<HealthSleepSegment> { onRead?.invoke(); return segments }
    override suspend fun workouts(fromMillis: Long, toMillis: Long): List<HealthEvent> {
        onRead?.invoke()
        if (denyWorkouts) throw SecurityException("denied")
        return workouts
    }
    override suspend fun oldestReading(categories: Set<HealthCategory>) = oldest
}

class HealthSyncTest {
    @Test fun `one app's total is its records of that day, by their own clock`() {
        val zone = ZoneId.of("Australia/Melbourne")
        val day = java.time.LocalDate.of(2026, 3, 9)
        fun at(date: java.time.LocalDate, minutes: Long) = date.atStartOfDay(zone).toInstant().plusSeconds(minutes * 60)
        fun span(from: Long, to: Long, value: Double, date: java.time.LocalDate = day, offset: java.time.ZoneOffset? = null) =
            HealthSpan(at(date, from), offset, at(date, to), value)
        fun total(vararg spans: HealthSpan) = HealthSpan.total(spans.toList(), day, zone)
        // One record for the whole day, still running, beside yesterday's and tomorrow's.
        assertEquals(3651.0, total(span(0, 1440, 3651.0), span(0, 1440, 9000.0, day.minusDays(1)), span(0, 1440, 7.0, day.plusDays(1)))!!, 0.0)
        // Short records add up, also when one runs past midnight.
        assertEquals(60.0, total(span(600, 610, 10.0), span(610, 620, 20.0), span(1435, 1450, 30.0), span(-5, 5, 99.0))!!, 0.0)
        // A walk inside a longer record, and a record written twice, count once.
        assertEquals(500.0, total(span(600, 610, 40.0), span(0, 1440, 500.0), span(0, 1440, 500.0))!!, 0.0)
        // The record's own offset decides its day after a trip.
        assertEquals(5.0, total(span(-120, -60, 5.0, offset = java.time.ZoneOffset.ofHours(14)))!!, 0.0)
        assertEquals(null, total(span(0, 1440, 9000.0, day.minusDays(1))))
    }

    private val utc = ZoneId.of("UTC")
    private val noon = ZonedDateTime.of(2026, 12, 9, 12, 0, 0, 0, utc).toInstant().toEpochMilli()
    private val dest = LocationBinding("d1", "default", "hermes.local")

    private fun seg(id: String, stage: HealthSleepStage, startH: Double, endH: Double, source: String = "app", watch: Boolean = false): HealthSleepSegment {
        val base = ZonedDateTime.of(2026, 12, 8, 22, 0, 0, 0, utc).toInstant().toEpochMilli()
        return HealthSleepSegment(id, stage, base + (startH * H).toLong(), base + (endH * H).toLong(), source, watch)
    }

    @Test fun `a night is named by the morning it ends and summed in minutes`() {
        val segs = listOf(
            seg("1", HealthSleepStage.CORE, 1.0, 4.0), seg("2", HealthSleepStage.DEEP, 4.0, 5.0),
            seg("3", HealthSleepStage.REM, 5.0, 6.0), seg("4", HealthSleepStage.AWAKE, 6.0, 6.5),
        )
        val night = HealthSleepNights.summaries(segs, utc).single()
        assertEquals("2026-12-09", night.date)
        assertEquals(HealthValue.Number(300.0), night.data["asleep"])
        assertEquals(HealthValue.Number(30.0), night.data["awake"])
        assertEquals(HealthValue.Number(180.0), night.data["core"])
        assertEquals(HealthValue.Number(1.0), night.data["wake_count"])
        assertEquals(HealthValue.Text("2026-12-08T23:00:00Z"), night.data["bedtime"])
        assertNull(night.data["unspecified"])
        // No explicit in-bed: first start to last end.
        assertEquals(HealthValue.Number(330.0), night.data["in_bed"])
    }

    @Test fun `a watch beats a longer phone recording on the same night`() {
        val phone = listOf(seg("p", HealthSleepStage.ASLEEP, 0.0, 9.0, "Phone app"))
        val watch = listOf(seg("w", HealthSleepStage.ASLEEP, 1.0, 5.0, "Watch", watch = true))
        val night = HealthSleepNights.summaries(phone + watch, utc).single()
        assertEquals("Watch", night.source)
        assertEquals(HealthValue.Number(240.0), night.data["asleep"])
        assertEquals(HealthValue.Number(240.0), night.data["unspecified"])
    }

    @Test fun `the night window runs noon to noon`() {
        val morning = ZonedDateTime.of(2026, 12, 9, 0, 0, 0, 0, utc).toInstant().toEpochMilli()
        val (from, to) = HealthSleepNights.window(morning, morning + 24 * H, utc)
        assertEquals(morning - 12 * H, from)
        assertEquals(morning + 12 * H, to)
        assertEquals(morning, HealthSleepNights.nightEnding(morning - H, utc))
        assertEquals(morning + 24 * H, HealthSleepNights.nightEnding(morning + 13 * H, utc))
    }

    @Test fun `a batch writes the host's shape`() {
        val bucket = HealthBucket(0, H, sum = 5.0, source = "s".repeat(200))
        val batch = HealthBatch(
            computedAtMillis = 0, deviceName = "Pixel", zone = utc, categories = listOf(HealthCategory.SLEEP, HealthCategory.ACTIVITY),
            windows = listOf(HealthWindow("steps", HealthGrain.HOUR, "count", 0, H, listOf(bucket))),
            events = listOf(HealthEvent("e1", HealthEventKind.WORKOUT, "workout", 0, H, data = mapOf("activity" to HealthValue.Text("running")))),
            deleted = listOf("gone"),
        ).toJson()
        assertEquals(listOf("activity", "sleep"), batch["categories"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("Pixel", batch["device"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        val b = batch["windows"]!!.jsonArray[0].jsonObject["buckets"]!!.jsonArray[0].jsonObject
        assertEquals(120, b["source"]!!.jsonPrimitive.content.length)
        assertEquals("1970-01-01T00:00:00Z", b["start"]!!.jsonPrimitive.content)
        assertEquals("running", batch["events"]!!.jsonArray[0].jsonObject["data"]!!.jsonObject["activity"]!!.jsonPrimitive.content)
        assertEquals("gone", batch["deleted"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals(JsonArray(emptyList()), batch["voice_readers"])
    }

    @Test fun `split keeps windows whole and halves cut a big part`() {
        fun window(m: String, n: Int) = HealthWindow(m, HealthGrain.DAY, "u", 0, H, List(n) { HealthBucket(it * H, (it + 1) * H, sum = 1.0) })
        val batch = HealthBatch(computedAtMillis = 0, deviceName = "d", zone = utc, categories = emptyList(), windows = listOf(window("a", 3), window("b", 3), window("c", 10)))
        val parts = batch.split(limit = 5)
        assertEquals(listOf(listOf("a"), listOf("b"), listOf("c")), parts.map { p -> p.windows.map { it.metric } })
        assertEquals(setOf(batch.batchId), setOf(batch.batchId))
        assertEquals(2, batch.halves().size)
        assertEquals(1, batch.copy(windows = listOf(window("c", 10))).halves().size)
        val ids = parts.map { it.batchId }.toSet()
        assertEquals(3, ids.size)
    }

    @Test fun `events the host won't keep stay on the phone`() {
        assertTrue(HealthEvent("a", HealthEventKind.SLEEP, "sleep", 0, H).fitsHost)
        assertFalse(HealthEvent("a", HealthEventKind.SLEEP, "sleep", H, 0).fitsHost)
        assertFalse(HealthEvent("a", HealthEventKind.SLEEP, "sleep", 0, 8 * 24 * H).fitsHost)
    }

    @Test fun `window prints change with what the window says`() {
        val w = HealthWindow("steps", HealthGrain.DAY, "count", 0, H, listOf(HealthBucket(0, H, sum = 1.0)))
        val a = HealthBatch(computedAtMillis = 0, deviceName = "d", zone = utc, categories = listOf(HealthCategory.ACTIVITY), windows = listOf(w))
        val b = a.copy(windows = listOf(w.copy(buckets = listOf(HealthBucket(0, H, sum = 2.0)))), batchId = "other", computedAtMillis = 5)
        assertEquals(a.windowPrints()[0].first, b.windowPrints()[0].first)
        assertTrue(a.windowPrints()[0].second != b.windowPrints()[0].second)
        assertEquals(a.windowPrints(), a.copy(batchId = "x", computedAtMillis = 9, otherProfiles = true).windowPrints())
    }

    @Test fun `catalog sanity`() {
        assertEquals(HealthMetric.entries.size, HealthMetric.entries.map { it.wire }.toSet().size)
        assertTrue(HealthMetric.keptByEveryHost.all { it in HealthMetric.entries })
        assertEquals(HealthAggregation.SUM, HealthMetric.STEPS.aggregation)
        assertEquals(listOf(HealthMetric.HEART_RATE, HealthMetric.RESTING_HEART_RATE, HealthMetric.HEART_RATE_VARIABILITY_RMSSD), HealthCategory.HEART.metrics)
        assertFalse(HealthCategory.SLEEP.hasDetailedReadings)
        assertEquals(HealthCategory.NUTRITION, HealthCategory.fromWire("nutrition"))
    }

    private fun prefs(vararg c: HealthCategory) = HealthSyncPreferences(destination = dest, categories = c.toSet(), history = HealthHistoryDepth.DAYS_30)

    @Test fun `a first pass agrees a key and sends recent days, events and history`() = runBlocking {
        val host = HealthHost()
        val source = FakeSource().apply {
            oldest = noon - 100 * 24 * H
            segments = listOf(seg("s1", HealthSleepStage.CORE, 1.0, 5.0))
            workouts = listOf(HealthEvent("w1", HealthEventKind.WORKOUT, "workout", noon - 5 * H, noon - 4 * H))
        }
        val keys = Keys()
        val engine = HealthSyncEngine(keys, host.call, source, "Pixel", now = { noon }, zone = { utc })
        val p = prefs(HealthCategory.ACTIVITY, HealthCategory.SLEEP, HealthCategory.WORKOUTS)
        assertEquals(HealthPassOutcome.Synced, engine.sync(p))
        assertNotNull(keys.key)
        // Metrics the host's status didn't list: only what every plugin keeps.
        val metricsSent = host.batches.flatMap { it["windows"]!!.jsonArray }.map { it.jsonObject["metric"]!!.jsonPrimitive.content }.toSet()
        assertEquals(setOf("steps", "distance_walking_running", "active_energy", "flights_climbed", "sleep"), metricsSent)
        val events = host.batches.flatMap { it["events"]!!.jsonArray }.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertTrue(events.containsAll(listOf("w1", "s1")))
        // History walked back to the 30-day start in 30-day steps, hourly buckets only inside the hourly floor.
        assertNotNull(engine.state.backfillCursorMillis)
        assertEquals(engine.state.historyStartMillis, engine.state.backfillCursorMillis)
        assertTrue(engine.state.lastSyncMillis == noon)
        assertTrue(source.bucketCalls.none { it.second == "hour" && it.third.first < noon - 31 * 24 * H })
    }

    @Test fun `a host that lists metrics gets those the phone can read`() = runBlocking {
        val host = HealthHost(metrics = listOf("steps", "body_mass", "blood_glucose", "not_a_metric"))
        val engine = HealthSyncEngine(Keys(), host.call, FakeSource(), "Pixel", now = { noon }, zone = { utc })
        engine.sync(prefs(HealthCategory.ACTIVITY, HealthCategory.BODY, HealthCategory.OTHER))
        val sent = host.batches.flatMap { it["windows"]!!.jsonArray }.map { it.jsonObject["metric"]!!.jsonPrimitive.content }.toSet()
        assertEquals(setOf("steps", "body_mass", "blood_glucose"), sent)
    }

    @Test fun `an unchanged second pass skips the recent windows the host already has`() = runBlocking {
        val host = HealthHost()
        val engine = HealthSyncEngine(Keys(), host.call, FakeSource(), "Pixel", now = { noon }, zone = { utc })
        val p = prefs(HealthCategory.ACTIVITY)
        engine.sync(p)
        val before = host.batches.size
        engine.sync(p)
        val after = host.batches.drop(before).flatMap { it["windows"]!!.jsonArray }
        assertTrue(after.isEmpty())
    }

    @Test fun `a changed voice reader list is sent at once as a keepalive`() = runBlocking {
        val host = HealthHost()
        val engine = HealthSyncEngine(Keys(), host.call, FakeSource(), "Pixel", now = { noon }, zone = { utc })
        engine.sync(prefs(HealthCategory.ACTIVITY))
        val before = host.batches.size
        engine.sync(prefs(HealthCategory.ACTIVITY).copy(voiceReaders = listOf("gemini")))
        val keepalive = host.batches[before]
        assertEquals(JsonArray(listOf(JsonPrimitive("gemini"))), keepalive["voice_readers"])
        assertTrue(keepalive["windows"]!!.jsonArray.isEmpty())
    }

    @Test fun `a new store on the host sends everything again with a new key`() = runBlocking {
        val host = HealthHost()
        val keys = Keys()
        val engine = HealthSyncEngine(keys, host.call, FakeSource(), "Pixel", now = { noon }, zone = { utc })
        val p = prefs(HealthCategory.ACTIVITY)
        engine.sync(p)
        val firstKid = keys.key!!.kid
        host.generation = "g2"; host.key = null
        assertEquals(HealthPassOutcome.Synced, engine.sync(p))
        assertTrue(keys.key!!.kid != firstKid)
        assertEquals("g2", engine.state.generation)
    }

    @Test fun `host errors pause or fail the pass`() = runBlocking {
        fun run(status: Int, detail: String): HealthPassOutcome {
            val host = HealthHost().apply { ingestError = DashboardHttpException(status, detail) }
            val engine = HealthSyncEngine(Keys(), host.call, FakeSource(), "Pixel", now = { noon }, zone = { utc })
            return runBlocking { engine.sync(prefs(HealthCategory.ACTIVITY)) }
        }
        assertEquals(HealthPassOutcome.Paused(SyncPause.SignInRequired), run(401, "x"))
        assertEquals(HealthPassOutcome.Paused(SyncPause.PluginMissing), run(404, "Not Found"))
        assertEquals(HealthPassOutcome.Paused(SyncPause.Refused("too many devices")), run(409, "too many devices"))
        assertTrue(run(500, "boom") is HealthPassOutcome.Failed)
        assertEquals(HealthPassOutcome.Off, HealthSyncEngine(Keys(), HealthHost().call, FakeSource(), "d").sync(HealthSyncPreferences()))
    }

    @Test fun `turning off wipes the host and forgets the key but keeps the id`() = runBlocking {
        val host = HealthHost()
        val keys = Keys()
        val engine = HealthSyncEngine(keys, host.call, FakeSource(), "Pixel", now = { noon }, zone = { utc })
        engine.sync(prefs(HealthCategory.ACTIVITY))
        val id = engine.state.deviceId
        assertTrue(engine.turnOff(deleteFromHost = true))
        assertNull(keys.key)
        assertEquals(id, engine.state.deviceId)
        assertNull(engine.state.generation)
        assertTrue(host.paths.last().startsWith("POST /wipe"))
    }

    @Test fun `preferences and state round trip`() {
        val p = HealthSyncPreferences(dest, setOf(HealthCategory.HEART, HealthCategory.SLEEP), HealthHistoryDepth.YEAR, true, listOf("gemini"))
        assertEquals(p, HealthSyncPreferences.fromJson(Json.parseToJsonElement(p.toJson().toString())))
        val s = HealthSyncState(generation = "g", hostMetrics = setOf("steps"), recentWindows = mapOf("k" to "v"), backfillCursorMillis = 5, olderHoursCursorMillis = 7, destination = dest)
        assertEquals(s, HealthSyncState.fromJson(Json.parseToJsonElement(s.toJson().toString())))
    }

    @Test fun `history depth days`() {
        assertEquals(30, HealthHistoryDepth.DEFAULT.days)
        assertNull(HealthHistoryDepth.ALL.days)
    }

    @Test fun `denied reads omit empty replacement windows and keep cursors intact`() = runBlocking {
        val host = HealthHost(metrics = listOf("steps", "body_mass"))
        val source = FakeSource().apply {
            deniedMetrics = setOf(HealthMetric.BODY_MASS); denyWorkouts = true
            segments = listOf(seg("s1", HealthSleepStage.CORE, 1.0, 5.0))
        }
        val engine = HealthSyncEngine(Keys(), host.call, source, "Pixel", now = { noon }, zone = { utc })
        assertTrue(engine.sync(prefs(HealthCategory.ACTIVITY, HealthCategory.BODY, HealthCategory.WORKOUTS, HealthCategory.SLEEP)) is HealthPassOutcome.Failed)
        val sent = host.batches.flatMap { it["windows"]!!.jsonArray }.map { it.jsonObject["metric"]!!.jsonPrimitive.content }.toSet()
        assertTrue("steps" in sent && "body_mass" !in sent)
        assertNull(engine.state.eventsUpToMillis); assertNull(engine.state.lastSyncMillis); assertNull(engine.state.recentWholeAtMillis)
    }

    @Test fun `denied history chunk stops backfill without advancing cursor past denied range`() = runBlocking {
        val recentBoundary = HealthDays.addDays(HealthDays.startOfDay(noon, utc), -(HealthSyncLimits.RECOMPUTED_DAYS - 1).toLong(), utc)
        val engine = HealthSyncEngine(Keys(), HealthHost(metrics = listOf("steps")).call, FakeSource().apply { denyBeforeMillis = recentBoundary }, "Pixel", now = { noon }, zone = { utc })
        assertEquals(HealthPassOutcome.Synced, engine.sync(prefs(HealthCategory.ACTIVITY).copy(history = HealthHistoryDepth.DAYS_90)))
        assertEquals(recentBoundary, engine.state.backfillCursorMillis)
        assertTrue(engine.state.backfillCursorMillis!! > engine.state.historyStartMillis!!)
    }

    @Test fun `destination change mid-pass aborts without advancing checkpoints`() = runBlocking {
        var stillBound = true
        val engine = HealthSyncEngine(Keys(), HealthHost().call, FakeSource().apply { onRead = { stillBound = false } }, "Pixel", now = { noon }, zone = { utc })
        assertEquals(HealthPassOutcome.Aborted, engine.sync(prefs(HealthCategory.ACTIVITY)) { stillBound })
        assertNull(engine.state.lastSyncMillis); assertNull(engine.state.eventsUpToMillis); assertTrue(engine.state.recentWindows.isEmpty())
    }

    private fun HealthHost.windows(grain: String) =
        batches.flatMap { it["windows"]!!.jsonArray }.map { it.jsonObject }.filter { it["grain"]!!.jsonPrimitive.content == grain }

    private fun List<JsonObject>.buckets() = sumOf { it["buckets"]!!.jsonArray.size }

    @Test fun `hourly values go as far back as the chosen history, in uploads the host takes`() = runBlocking {
        val host = HealthHost()
        val source = FakeSource().apply { wornSinceMillis = 0 }
        val engine = HealthSyncEngine(Keys(), host.call, source, "Pixel", now = { noon }, zone = { utc })
        assertEquals(HealthPassOutcome.Synced, engine.sync(prefs(HealthCategory.ACTIVITY).copy(history = HealthHistoryDepth.YEAR)))
        // Four metrics, a year and today.
        assertEquals(4 * 366, host.windows("day").buckets())
        assertEquals(4 * 366 * 24, host.windows("hour").buckets())
        // health_store.py's MAX_ITEMS and MAX_WINDOWS, and the 2 MiB of JSON that stay under its body limit.
        host.batches.forEach { batch ->
            val windows = batch["windows"]!!.jsonArray.map { it.jsonObject }
            assertTrue(windows.buckets() <= 6_000 && windows.size <= 200)
            assertTrue(batch.toString().toByteArray().size <= HealthSyncLimits.MAX_BATCH_BYTES)
        }
    }

    /** What a version that sent 30 days of hourly values left behind after its walk through [history]. */
    private suspend fun olderState(host: HealthHost, keys: Keys, p: HealthSyncPreferences): HealthSyncState {
        val engine = HealthSyncEngine(keys, host.call, FakeSource(), "Pixel", now = { noon }, zone = { utc })
        engine.sync(p)
        host.batches.clear()
        return HealthSyncState.fromJson(JsonObject(engine.state.toJson() - "olderHoursCursor"))
    }

    private val monthAgo = HealthDays.startOfDay(noon, utc) - 30 * 24 * H

    private fun FakeSource.olderHourReads() = bucketCalls.filter { it.second == "hour" && it.third.second <= monthAgo }.map { it.third }

    @Test fun `after an update the older hours go once, and take nothing from the host`() = runBlocking {
        val host = HealthHost(metrics = listOf("steps"))
        val keys = Keys()
        val p = prefs(HealthCategory.ACTIVITY).copy(history = HealthHistoryDepth.YEAR)
        val older = olderState(host, keys, p)
        // The phone keeps 100 days, the host may have the whole year.
        val since = HealthDays.startOfDay(noon, utc) - 100 * 24 * H
        val source = FakeSource().apply { wornSinceMillis = since }
        val engine = HealthSyncEngine(keys, host.call, source, "Pixel", initial = older, now = { noon }, zone = { utc })
        engine.sync(p)
        val sent = host.batches.flatMap { it["windows"]!!.jsonArray }.map { it.jsonObject }
        val format = HealthDateFormat(utc)
        assertEquals(70 * 24, sent.filter { it["to"]!!.jsonPrimitive.content <= format.string(monthAgo) }.buckets())
        assertEquals(format.string(since), sent.minOf { it["from"]!!.jsonPrimitive.content })
        assertTrue(sent.none { it["buckets"]!!.jsonArray.isEmpty() })

        source.bucketCalls.clear()
        engine.sync(p)
        assertTrue(source.olderHourReads().isEmpty())
    }

    @Test fun `older hours that were denied go once they are allowed`() = runBlocking {
        val host = HealthHost(metrics = listOf("steps"))
        val keys = Keys()
        val p = prefs(HealthCategory.ACTIVITY).copy(history = HealthHistoryDepth.YEAR)
        val source = FakeSource().apply { denyBeforeMillis = monthAgo }
        val engine = HealthSyncEngine(keys, host.call, source, "Pixel", initial = olderState(host, keys, p), now = { noon }, zone = { utc })
        engine.sync(p)
        assertEquals(monthAgo, engine.state.olderHoursCursorMillis)
        source.denyBeforeMillis = null
        engine.sync(p)
        assertEquals(engine.state.historyStartMillis, source.olderHourReads().minOf { it.first })
    }

    @Test fun `older hours follow a history made longer again, each once`() = runBlocking {
        fun depth(history: HealthHistoryDepth) = prefs(HealthCategory.ACTIVITY).copy(history = history)
        // The old version went back 90 days or a year; this one sees 90 days first, then a year.
        for (before in listOf(HealthHistoryDepth.DAYS_90, HealthHistoryDepth.YEAR)) {
            val host = HealthHost(metrics = listOf("steps"))
            val keys = Keys()
            val source = FakeSource()
            val engine = HealthSyncEngine(keys, host.call, source, "Pixel", initial = olderState(host, keys, depth(before)), now = { noon }, zone = { utc })
            engine.sync(depth(HealthHistoryDepth.DAYS_90))
            assertEquals(engine.state.historyStartMillis, source.olderHourReads().minOf { it.first })
            repeat(2) { engine.sync(depth(HealthHistoryDepth.YEAR)) }
            assertEquals(engine.state.historyStartMillis, source.olderHourReads().minOf { it.first })
            assertEquals(335 * 24 * H, source.olderHourReads().sumOf { it.second - it.first })
        }
    }

    @Test fun `older hours stopped by the read quota go on in the next pass`() = runBlocking {
        val host = HealthHost(metrics = listOf("steps"))
        val keys = Keys()
        val p = prefs(HealthCategory.ACTIVITY).copy(history = HealthHistoryDepth.YEAR)
        val older = olderState(host, keys, p)
        val source = FakeSource().apply { readsLeft = 4 }
        val engine = HealthSyncEngine(keys, host.call, source, "Pixel", initial = older, now = { noon }, zone = { utc })
        assertTrue(engine.sync(p) is HealthPassOutcome.Failed)
        // Two reads for the recent days, then two months.
        assertEquals(HealthDays.startOfDay(noon, utc) - 90 * 24 * H, engine.state.olderHoursCursorMillis)
        source.readsLeft = null
        assertEquals(HealthPassOutcome.Synced, engine.sync(p))
        val hours = source.bucketCalls.filter { it.second == "hour" }.map { it.third }.filter { it.second < noon - 29 * 24 * H }
        assertEquals(hours.size, hours.toSet().size)
        assertEquals(engine.state.historyStartMillis, hours.minOf { it.first })
    }

    @Test fun `months without a value aren't read by the hour`() = runBlocking {
        val source = FakeSource().apply { wornSinceMillis = noon - 40 * 24 * H }
        val host = HealthHost(metrics = listOf("steps"))
        val engine = HealthSyncEngine(Keys(), host.call, source, "Pixel", now = { noon }, zone = { utc })
        engine.sync(prefs(HealthCategory.ACTIVITY).copy(history = HealthHistoryDepth.YEAR))
        assertEquals(3, source.bucketCalls.count { it.second == "hour" })
        // Nor told to the host as empty: it may have hours from before Health Connect deleted them.
        assertEquals(3, host.windows("hour").size)
        assertEquals(HealthDateFormat(utc).string(noon - 40 * 24 * H), host.windows("hour").minOf { it["from"]!!.jsonPrimitive.content })
    }

    @Test fun `recent days without a value are still told to the host as empty`() = runBlocking {
        val host = HealthHost(metrics = listOf("steps"))
        HealthSyncEngine(Keys(), host.call, FakeSource().apply { wornSinceMillis = Long.MAX_VALUE }, "Pixel", now = { noon }, zone = { utc })
            .sync(prefs(HealthCategory.ACTIVITY))
        assertTrue(host.windows("hour").single()["buckets"]!!.jsonArray.isEmpty())
    }

    @Test fun `an upload waiting for a busy host isn't sent once the choices behind it changed`() = runTest {
        val host = HealthHost().apply { busyAnswers = 1 }
        val engine = HealthSyncEngine(Keys(), host.call, FakeSource(), "Pixel", now = { noon }, zone = { utc })
        assertEquals(HealthPassOutcome.Aborted, engine.sync(prefs(HealthCategory.ACTIVITY)) { host.offered.isEmpty() })
        assertEquals(1, host.offered.size)
        assertTrue(host.batches.isEmpty())
    }

    @Test fun `a used up read quota keeps the place and the next pass goes on from it`() {
        listOf(IllegalStateException("API call quota exceeded"), UnsupportedOperationException("quota")).forEach(::checkQuota)
    }

    private fun checkQuota(error: Exception) = runBlocking {
        val source = FakeSource().apply { readsLeft = 7; quotaError = error }
        val engine = HealthSyncEngine(Keys(), HealthHost(metrics = listOf("steps")).call, source, "Pixel", now = { noon }, zone = { utc })
        val p = prefs(HealthCategory.ACTIVITY).copy(history = HealthHistoryDepth.YEAR)
        assertTrue(engine.sync(p) is HealthPassOutcome.Failed)
        // Two reads for the recent days and two for each of two months; the seventh is a month that didn't go.
        val reached = engine.state.backfillCursorMillis!!
        assertEquals(HealthDays.addDays(HealthDays.startOfDay(noon, utc), -62, utc), reached)
        source.readsLeft = null
        source.bucketCalls.clear()
        assertEquals(HealthPassOutcome.Synced, engine.sync(p))
        assertTrue(source.bucketCalls.drop(2).all { it.third.second <= reached })
        assertEquals(engine.state.historyStartMillis, engine.state.backfillCursorMillis)
    }

    @Test fun `a host that is busy gets the same upload again, for a minute`() = runTest {
        val host = HealthHost().apply { busyAnswers = 5 }
        val engine = HealthSyncEngine(Keys(), host.call, FakeSource(), "Pixel", now = { noon }, zone = { utc })
        assertEquals(HealthPassOutcome.Synced, engine.sync(prefs(HealthCategory.ACTIVITY)))
        assertEquals(62_000L, currentTime)
        assertEquals(List(6) { host.offered.first() }, host.offered.take(6))
        assertEquals(host.batches.map { it["batch_id"]!!.jsonPrimitive.content }, host.offered.drop(5))

        host.busyAnswers = Int.MAX_VALUE
        assertTrue(engine.sync(prefs(HealthCategory.HEART)) is HealthPassOutcome.Failed)
        assertEquals(124_000L, currentTime)
    }
}
