package app.conduit.android.health

import app.conduit.android.data.tr
import app.conduit.android.location.HealthCrypto
import app.conduit.android.location.HostCall
import app.conduit.android.location.HostKeyConflict
import app.conduit.android.location.LocationBinding
import app.conduit.android.location.SealedHostClient
import app.conduit.android.location.SealedKeyStore
import app.conduit.android.location.SealedRouteMissing
import app.conduit.android.location.SealingScheme
import app.conduit.android.location.SyncPause
import app.conduit.android.location.bool
import app.conduit.android.location.long
import app.conduit.android.location.string
import app.conduit.android.net.BoundDestinationChangedException
import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.buildJsonObject
import java.io.IOException
import java.time.ZoneId

/** What the user chose to share (iOS `HealthSyncPreferences`). Off while there is no destination or no category. */
data class HealthSyncPreferences(
    /** The profile on the dashboard the data goes to, fixed when sharing is first turned on. */
    val destination: LocationBinding? = null,
    val categories: Set<HealthCategory> = emptySet(),
    val history: HealthHistoryDepth = HealthHistoryDepth.DEFAULT,
    val otherProfiles: Boolean = false,
    val voiceReaders: List<String> = emptyList(),
) {
    val isOn: Boolean get() = destination != null && categories.isNotEmpty()

    fun toJson(): JsonObject = JsonObject(
        buildMap {
            destination?.let { put("destination", it.toJson()) }
            put("categories", JsonArray(categories.map { JsonPrimitive(it.wire) }.sortedBy { it.content }))
            put("history", JsonPrimitive(history.wire))
            put("otherProfiles", JsonPrimitive(otherProfiles))
            put("voiceReaders", JsonArray(voiceReaders.map { JsonPrimitive(it) }))
        },
    )

    companion object {
        fun fromJson(value: JsonElement?): HealthSyncPreferences {
            val obj = value as? JsonObject ?: return HealthSyncPreferences()
            return HealthSyncPreferences(
                destination = LocationBinding.fromJson(obj["destination"]),
                categories = (obj["categories"] as? JsonArray).orEmpty().mapNotNull { HealthCategory.fromWire((it as? JsonPrimitive)?.contentOrNull) }.toSet(),
                history = HealthHistoryDepth.fromWire(obj.string("history")) ?: HealthHistoryDepth.DEFAULT,
                otherProfiles = obj.bool("otherProfiles") ?: false,
                voiceReaders = (obj["voiceReaders"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
            )
        }
    }
}

/** What the app remembers about sending. */
data class HealthSyncState(
    /** This phone's id on the host, kept so the host's copy can still be deleted. */
    val deviceId: String = app.conduit.android.location.LocationIds.hex(16),
    val generation: String? = null,
    /** The metrics the host keeps; null until its status said (an older plugin gets only [HealthMetric.keptByEveryHost]). */
    val hostMetrics: Set<String>? = null,
    /** Hash of each recent window the host took, by window key. */
    val recentWindows: Map<String, String> = emptyMap(),
    val recentWholeAtMillis: Long? = null,
    /** Backfill walks back from here to [historyStartMillis]; null when it hasn't started. */
    val backfillCursorMillis: Long? = null,
    val historyStartMillis: Long? = null,
    val backfilledCategories: Set<HealthCategory>? = null,
    /** How far back hourly values went after an update ([HealthSyncEngine.sendOlderHours]); null before that, 0 when the backfill sent them all. */
    val olderHoursCursorMillis: Long? = null,
    /** Events (workouts, sleep stages) are sent up to here. */
    val eventsUpToMillis: Long? = null,
    val lastSyncMillis: Long? = null,
    val lastAttemptMillis: Long? = null,
    val pause: SyncPause? = null,
    val sentOtherProfiles: Boolean? = null,
    val sentVoiceReaders: List<String>? = null,
    val destination: LocationBinding? = null,
) {
    /** Everything the host held goes again: a new key or a new store. */
    fun restarted(): HealthSyncState = copy(
        recentWindows = emptyMap(), recentWholeAtMillis = null, backfillCursorMillis = null, historyStartMillis = null,
        backfilledCategories = null, eventsUpToMillis = null, sentOtherProfiles = null, sentVoiceReaders = null,
    )

    fun toJson(): JsonObject = JsonObject(
        buildMap {
            put("deviceId", JsonPrimitive(deviceId))
            generation?.let { put("generation", JsonPrimitive(it)) }
            hostMetrics?.let { put("hostMetrics", JsonArray(it.sorted().map { m -> JsonPrimitive(m) })) }
            put("recentWindows", JsonObject(recentWindows.mapValues { JsonPrimitive(it.value) }))
            recentWholeAtMillis?.let { put("recentWholeAt", JsonPrimitive(it)) }
            backfillCursorMillis?.let { put("backfillCursor", JsonPrimitive(it)) }
            historyStartMillis?.let { put("historyStart", JsonPrimitive(it)) }
            backfilledCategories?.let { put("backfilledCategories", JsonArray(it.map { c -> JsonPrimitive(c.wire) })) }
            olderHoursCursorMillis?.let { put("olderHoursCursor", JsonPrimitive(it)) }
            eventsUpToMillis?.let { put("eventsUpTo", JsonPrimitive(it)) }
            lastSyncMillis?.let { put("lastSync", JsonPrimitive(it)) }
            sentOtherProfiles?.let { put("sentOtherProfiles", JsonPrimitive(it)) }
            sentVoiceReaders?.let { put("sentVoiceReaders", JsonArray(it.map { r -> JsonPrimitive(r) })) }
            destination?.let { put("destination", it.toJson()) }
        },
    )

    companion object {
        fun fromJson(value: JsonElement?): HealthSyncState {
            val obj = value as? JsonObject ?: return HealthSyncState()
            val id = obj.string("deviceId")?.takeIf { app.conduit.android.location.LocationIds.isValidWireId(it) }
            return HealthSyncState(
                deviceId = id ?: app.conduit.android.location.LocationIds.hex(16),
                generation = obj.string("generation"),
                hostMetrics = (obj["hostMetrics"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet(),
                recentWindows = (obj["recentWindows"] as? JsonObject)?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }?.toMap().orEmpty(),
                recentWholeAtMillis = obj.long("recentWholeAt"),
                backfillCursorMillis = obj.long("backfillCursor"),
                historyStartMillis = obj.long("historyStart"),
                backfilledCategories = (obj["backfilledCategories"] as? JsonArray)?.mapNotNull { HealthCategory.fromWire((it as? JsonPrimitive)?.contentOrNull) }?.toSet(),
                olderHoursCursorMillis = obj.long("olderHoursCursor"),
                eventsUpToMillis = obj.long("eventsUpTo"),
                lastSyncMillis = obj.long("lastSync"),
                sentOtherProfiles = obj.bool("sentOtherProfiles"),
                sentVoiceReaders = (obj["sentVoiceReaders"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                destination = LocationBinding.fromJson(obj["destination"]),
            )
        }
    }
}

/** Reads what Health Connect holds; a fake stands in for tests. */
interface HealthDataSource {
    /** Buckets for [metric] in [fromMillis, toMillis) at [grain] (hour or day). */
    suspend fun buckets(metric: HealthMetric, grain: HealthGrain, fromMillis: Long, toMillis: Long, zone: ZoneId): List<HealthBucket>
    /** What [app] alone recorded on the local day of [dayMillis], or null when it recorded nothing. Activity totals only. */
    suspend fun appTotal(metric: HealthMetric, dayMillis: Long, zone: ZoneId, app: String): Double?
    suspend fun sleepSegments(fromMillis: Long, toMillis: Long): List<HealthSleepSegment>
    suspend fun workouts(fromMillis: Long, toMillis: Long): List<HealthEvent>

    /** The first time any reading exists, so the years before the user had any go unscanned; null when unknown (history then walks to its start). */
    suspend fun oldestReading(categories: Set<HealthCategory>): Long?
}

/** The host's answer to a pass (iOS `HealthSyncEngine.Outcome`). */
sealed interface HealthPassOutcome {
    data object Synced : HealthPassOutcome
    data object Off : HealthPassOutcome
    data object Aborted : HealthPassOutcome
    data class Paused(val pause: SyncPause) : HealthPassOutcome
    data class Failed(val message: String) : HealthPassOutcome
}

/**
 * One sync pass: today and the days a watch may still fill in, new workouts and
 * sleep stages, and older history in steps (iOS `HealthSyncEngine`). Keeps no
 * Android state: the caller stores [state] and the key, and runs the pass from a
 * worker or when the app opens.
 */
class HealthSyncEngine(
    keys: SealedKeyStore,
    host: HostCall,
    private val source: HealthDataSource,
    private val deviceName: String,
    initial: HealthSyncState = HealthSyncState(),
    private val onState: (HealthSyncState) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val maxBatchBytes: Int = HealthSyncLimits.MAX_BATCH_BYTES,
) {
    private val client = SealedHostClient(BASE, HealthCrypto.scheme, keys, host, deviceName)
    private val keyStore = keys

    var state: HealthSyncState = initial
        private set

    var lastError: String? = null
        private set

    private var boundCheck: () -> Boolean = { true }

    private fun update(change: (HealthSyncState) -> HealthSyncState) {
        if (!boundCheck()) throw BoundDestinationChangedException()
        state = change(state)
        onState(state)
    }

    private inline fun <T> readOrNull(read: () -> T): T? = try { read() } catch (_: SecurityException) { null }

    suspend fun sync(preferences: HealthSyncPreferences, isStillBound: () -> Boolean = { true }): HealthPassOutcome {
        val destination = preferences.destination
        if (!preferences.isOn || destination == null) return HealthPassOutcome.Off
        if (!isStillBound()) return HealthPassOutcome.Aborted
        boundCheck = isStillBound
        return try {
            if (state.destination != destination) {
                // Health data never follows the user to another destination.
                keyStore.clear()
                update { HealthSyncState(deviceId = it.deviceId).copy(destination = destination) }
            }
            update { it.copy(pause = null) }
            lastError = null
            ensureKey()
            prepareHistory(preferences)
            val readersChanged = state.sentVoiceReaders != preferences.voiceReaders
            val profilesChanged = state.sentOtherProfiles != preferences.otherProfiles
            if (readersChanged || profilesChanged) sendKeepalive(preferences)
            val recentDenied = sendRecentDays(preferences)
            val eventsDenied = sendEvents(preferences)
            sendHistory(preferences)
            if (recentDenied || eventsDenied) {
                if (!boundCheck()) return HealthPassOutcome.Aborted
                return failed(tr("Health Connect denied access to some selected health data."))
            }
            update { it.copy(lastSyncMillis = now(), pause = null) }
            HealthPassOutcome.Synced
        } catch (_: BoundDestinationChangedException) {
            HealthPassOutcome.Aborted
        } catch (e: SealedRouteMissing) {
            pause(SyncPause.PluginMissing)
        } catch (e: DashboardHttpException) {
            val status = e.status
            when {
                status == 401 || status == 403 -> pause(SyncPause.SignInRequired)
                status == 404 ->
                    pause(SealedHostClient.pluginOffRemedy(e.detail)?.let { SyncPause.PluginOff(it) } ?: SyncPause.PluginMissing)
                status == 409 && HostKeyConflict.isKeyLoss(e.detail) -> {
                    if (!boundCheck()) return HealthPassOutcome.Aborted
                    // The host lost or replaced this phone's key: set it up again next pass.
                    keyStore.clear()
                    lastError = e.detail
                    HealthPassOutcome.Failed(e.detail)
                }
                status == 409 && HostKeyConflict.isNewerPluginStore(e.detail) -> pause(SyncPause.PluginMissing)
                status == 400 || status == 409 || status == 413 -> pause(SyncPause.Refused(e.detail))
                else -> failed(e.userMessage)
            }
        } catch (_: IOException) {
            failed(tr("Couldn't reach the host."))
        } catch (_: SealingScheme.Failure) {
            failed(tr("Couldn't agree a health key."))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Health Connect's client: IllegalStateException for a used up read quota on Android 14, other types
            // before it. The walk back has saved its place.
            failed(tr("Health Connect stopped answering for now. The next sync carries on from here."))
        } finally {
            boundCheck = { true }
        }
    }

    private fun pause(p: SyncPause): HealthPassOutcome {
        if (!boundCheck()) return HealthPassOutcome.Aborted
        update { it.copy(pause = p) }
        return HealthPassOutcome.Paused(p)
    }

    private fun failed(message: String): HealthPassOutcome {
        lastError = message
        return HealthPassOutcome.Failed(message)
    }

    /** The agreed key, set up again whenever the host doesn't know it. */
    private suspend fun ensureKey() {
        val status = client.request("GET", "/status", query = listOf("device_id" to state.deviceId))
        val generation = (status["generation"] as? JsonPrimitive)?.contentOrNull
        val hostKid = ((status["device"] as? JsonObject)?.get("kid") as? JsonPrimitive)?.contentOrNull
        if (generation != null && state.generation != null && state.generation != generation) {
            // A new store on the host: everything goes again.
            update { it.restarted() }
        }
        // What this host keeps, asked every pass so a plugin update brings the rest in.
        val metrics = (status["metrics"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.toSet()
        update { it.copy(hostMetrics = metrics) }
        val known = keyStore.load()
        if (known != null && known.kid == hostKid) {
            update { it.copy(generation = generation ?: it.generation) }
            return
        }
        if (!boundCheck()) throw BoundDestinationChangedException()
        client.clearKey()
        client.ensureKey(state.deviceId)
        // The host has nothing from this key yet.
        update { it.restarted().copy(generation = client.lastGeneration ?: generation) }
    }

    private fun metricsFor(category: HealthCategory): List<HealthMetric> {
        val kept = state.hostMetrics
        return category.metrics.filter { if (kept == null) it in HealthMetric.keptByEveryHost else it.wire in kept }
    }

    private fun newBatch(preferences: HealthSyncPreferences) = HealthBatch(
        computedAtMillis = now(),
        deviceName = deviceName,
        zone = zone(),
        categories = preferences.categories.toList(),
        detailed = emptyList(),
        voiceReaders = preferences.voiceReaders,
        otherProfiles = preferences.otherProfiles,
    )

    /** Fixes how far back sharing reaches: a shallower choice sends nothing older from then on. */
    private fun prepareHistory(preferences: HealthSyncPreferences) {
        val z = zone()
        val today = HealthDays.startOfDay(now(), z)
        val oldest = HealthDays.startOfDay(HealthSyncLimits.HOST_EARLIEST_MS + 12 * 3600_000L, z).let {
            if (it >= HealthSyncLimits.HOST_EARLIEST_MS + 12 * 3600_000L) it else HealthDays.addDays(it, 1, z)
        }
        val start = preferences.history.days?.let { maxOf(oldest, HealthDays.addDays(today, -it.toLong(), z)) } ?: oldest
        if (state.historyStartMillis != start) {
            update { it.copy(historyStartMillis = start, eventsUpToMillis = if (state.historyStartMillis == null || start < (state.historyStartMillis ?: 0)) null else it.eventsUpToMillis) }
        }
    }

    /**
     * Hourly values of days long past, from the first to the last there is: a window replaces its whole range,
     * and the host may still have hours that Health Connect has deleted.
     */
    private fun pastHours(metric: HealthMetric, hours: List<HealthBucket>): HealthWindow? = hours.firstOrNull()?.let {
        HealthWindow(metric.wire, HealthGrain.HOUR, metric.unit, it.startMillis, hours.last().endMillis, hours)
    }

    private suspend fun windows(
        preferences: HealthSyncPreferences, fromMillis: Long, toMillis: Long, past: Boolean = false,
    ): Pair<List<HealthWindow>, Boolean> {
        val z = zone()
        val out = ArrayList<HealthWindow>()
        var denied = false
        for (category in HealthCategory.entries.filter { it in preferences.categories }) {
            for (metric in metricsFor(category)) {
                val daily = readOrNull { source.buckets(metric, HealthGrain.DAY, fromMillis, toMillis, z) } ?: run { denied = true; continue }
                out.add(HealthWindow(metric.wire, HealthGrain.DAY, metric.unit, fromMillis, toMillis, daily))
                if (metric.hasHourlyBuckets) {
                    // Days without a value have no hours to ask for: Health Connect allows 2,000 reads in 15 minutes.
                    val hourly = if (daily.isEmpty()) daily
                    else readOrNull { source.buckets(metric, HealthGrain.HOUR, fromMillis, toMillis, z) } ?: run { denied = true; continue }
                    if (past) pastHours(metric, hourly)?.let(out::add)
                    else out.add(HealthWindow(metric.wire, HealthGrain.HOUR, metric.unit, fromMillis, toMillis, hourly))
                }
            }
        }
        if (HealthCategory.SLEEP in preferences.categories) {
            val (from, to) = HealthSleepNights.window(fromMillis, toMillis, z)
            val segments = readOrNull { source.sleepSegments(from, to) }
            if (segments != null) out.add(HealthWindow("sleep", HealthGrain.NIGHT, "min", from, to, HealthSleepNights.summaries(segments, z)))
            else denied = true
        }
        return out to denied
    }

    /** Today and the days before it a watch may still fill in: the windows that changed since the host took them, or all of them every few hours. */
    private suspend fun sendRecentDays(preferences: HealthSyncPreferences): Boolean {
        val z = zone()
        val at = now()
        val today = HealthDays.startOfDay(at, z)
        val from = HealthDays.addDays(today, -(HealthSyncLimits.RECOMPUTED_DAYS - 1).toLong(), z)
        val to = HealthDays.addDays(today, 1, z)
        val (wins, denied) = windows(preferences, from, to)
        var batch = newBatch(preferences).copy(windows = wins)
        val prints = batch.windowPrints()
        val whole = state.recentWholeAtMillis.let { it == null || at - it < 0 || at - it >= WHOLE_RESEND_MS }
        if (!whole) {
            val sent = state.recentWindows
            batch = batch.copy(windows = batch.windows.zip(prints).filter { (_, p) -> sent[p.first] != p.second }.map { it.first })
        }
        send(batch)
        update { s ->
            s.copy(
                recentWindows = if (denied) s.recentWindows + prints.toMap() else prints.toMap(),
                recentWholeAtMillis = if (whole && !denied) at else s.recentWholeAtMillis,
                backfillCursorMillis = if (denied) s.backfillCursorMillis else (s.backfillCursorMillis ?: from),
                sentOtherProfiles = if (denied && batch.isEmpty) s.sentOtherProfiles else preferences.otherProfiles,
                sentVoiceReaders = if (denied && batch.isEmpty) s.sentVoiceReaders else preferences.voiceReaders,
            )
        }
        return denied
    }

    /** New workouts and sleep stages since the last pass, each with its own id (the host keeps one per id). */
    private suspend fun sendEvents(preferences: HealthSyncPreferences): Boolean {
        val start = state.historyStartMillis ?: return false
        val z = zone()
        val upTo = now()
        // Re-reads the last day: a watch syncs late, and a re-sent id replaces itself.
        val from = state.eventsUpToMillis?.let { maxOf(start, it - 24 * 3600_000L) } ?: start
        val events = ArrayList<HealthEvent>()
        var denied = false
        if (HealthCategory.WORKOUTS in preferences.categories) {
            readOrNull { source.workouts(from, upTo) }?.let { events += it } ?: run { denied = true }
        }
        if (HealthCategory.SLEEP in preferences.categories) {
            readOrNull { source.sleepSegments(from, upTo) }?.forEach { seg ->
                events += HealthEvent(
                    id = seg.id, kind = HealthEventKind.SLEEP, metric = "sleep", startMillis = seg.startMillis, endMillis = seg.endMillis,
                    data = mapOf("stage" to HealthValue.Text(seg.stage.wire)), source = seg.source,
                )
            } ?: run { denied = true }
        }
        val fits = events.filter { it.fitsHost }
        if (fits.isNotEmpty()) send(newBatch(preferences).copy(events = fits, zone = z))
        if (!denied) update { it.copy(eventsUpToMillis = upTo) }
        return denied
    }

    /** One step further back per pass, newest first, until history is in. */
    private suspend fun sendHistory(preferences: HealthSyncPreferences) {
        val target = state.historyStartMillis ?: return
        val z = zone()
        if (state.backfilledCategories != preferences.categories) {
            // A category turned on after some history went still needs its older days: walk the range again.
            val today = HealthDays.startOfDay(now(), z)
            val from = HealthDays.addDays(today, -(HealthSyncLimits.RECOMPUTED_DAYS - 1).toLong(), z)
            update { it.copy(backfilledCategories = preferences.categories, backfillCursorMillis = from, olderHoursCursorMillis = 0) }
        }
        sendOlderHours(preferences, target)
        var cursor = state.backfillCursorMillis ?: return
        if (cursor <= target) return
        // Unknown (null): walk to the start of the chosen history; Health Connect can't say where its data begins.
        val floor = maxOf(target, source.oldestReading(preferences.categories)?.let { HealthDays.startOfDay(it, z) } ?: target)
        while (cursor > floor) {
            val start = maxOf(floor, HealthDays.addDays(cursor, -HealthSyncLimits.BACKFILL_CHUNK_DAYS.toLong(), z))
            val (wins, denied) = windows(preferences, start, cursor, past = true)
            send(newBatch(preferences).copy(windows = wins))
            if (denied) break
            // These windows had their hours, so the older hours are in as far back too.
            val hours = state.olderHoursCursorMillis.let { if (it == cursor) start else it }
            cursor = start
            update { it.copy(backfillCursorMillis = start, olderHoursCursorMillis = hours) }
        }
    }

    /**
     * After an update: versions before this one backfilled hourly values for 30 days only, so this sends the
     * rest of what they went through. A denied read keeps the place for a later pass.
     */
    private suspend fun sendOlderHours(preferences: HealthSyncPreferences, target: Long) {
        val z = zone()
        val backfilled = state.backfillCursorMillis ?: return
        var cursor = state.olderHoursCursorMillis ?: maxOf(backfilled, HealthDays.addDays(HealthDays.startOfDay(now(), z), -30, z))
        if (state.olderHoursCursorMillis == null) update { it.copy(olderHoursCursorMillis = cursor) }
        val metrics = preferences.categories.flatMap(::metricsFor).filter { it.hasHourlyBuckets }
        val floor = maxOf(target, backfilled)
        while (cursor > floor) {
            val start = maxOf(floor, HealthDays.addDays(cursor, -HealthSyncLimits.BACKFILL_CHUNK_DAYS.toLong(), z))
            val windows = metrics.mapNotNull { metric ->
                pastHours(metric, readOrNull { source.buckets(metric, HealthGrain.HOUR, start, cursor, z) } ?: return)
            }
            send(newBatch(preferences).copy(windows = windows))
            cursor = start
            update { it.copy(olderHoursCursorMillis = start) }
        }
    }

    /** An upload with nothing in it, so the host knows this phone is still sharing and what it lets read. */
    private suspend fun sendKeepalive(preferences: HealthSyncPreferences) {
        post(newBatch(preferences))
        update { it.copy(sentOtherProfiles = preferences.otherProfiles, sentVoiceReaders = preferences.voiceReaders) }
    }

    /** Posts a batch in parts the host takes, halving a part whose JSON is over the byte limit. */
    private suspend fun send(batch: HealthBatch) {
        if (batch.isEmpty) return
        for (part in batch.split()) sendPart(part)
    }

    private suspend fun sendPart(part: HealthBatch) {
        if (part.plaintext().size > maxBatchBytes) {
            val halves = part.halves()
            if (halves.size > 1) {
                halves.forEach { sendPart(it) }
                return
            }
        }
        post(part)
    }

    /** The host takes 120 uploads a minute and answers 429 to more, which a long history can reach: wait that minute out (iOS `post`). */
    private suspend fun post(batch: HealthBatch) {
        var wait = FIRST_BUSY_WAIT_MS
        while (true) {
            if (!boundCheck()) throw BoundDestinationChangedException()
            try {
                client.postSealed(state.deviceId, batch.batchId) { batch.plaintext() }
                return
            } catch (e: DashboardHttpException) {
                if (e.status != 429 || wait > LONGEST_BUSY_WAIT_MS) throw e
            }
            delay(wait)
            wait *= 2
        }
    }

    /**
     * Sharing turned off: forget the key, the cursors and the state, deleting this
     * phone's data on the host first when asked. True when the host confirmed it.
     */
    suspend fun turnOff(deleteFromHost: Boolean): Boolean {
        keyStore.clear()
        var deleted = false
        if (deleteFromHost) {
            try {
                client.request("POST", "/wipe", buildJsonObject { put("device_id", state.deviceId) })
                deleted = true
            } catch (e: DashboardHttpException) {
                // No health sync on this host any more: nothing left to delete. A profile that
                // turned the plugin off deleted nothing.
                if (e.status == 404 && SealedHostClient.pluginOffRemedy(e.detail) == null) deleted = true else lastError = e.userMessage
            } catch (_: BoundDestinationChangedException) {
                deleted = false
            } catch (_: IOException) {
                lastError = tr("Couldn't reach the host.")
            }
        }
        update { HealthSyncState(deviceId = it.deviceId) }
        return deleted
    }

    companion object {
        const val BASE = "/api/plugins/conduit_push/health"

        /** Every recent window goes again after this long, changed or not (iOS `healthWholeResend`). */
        const val WHOLE_RESEND_MS = 6L * 3600 * 1000

        /** Waits after a 429, doubling: 62 seconds in all. */
        private const val FIRST_BUSY_WAIT_MS = 2_000L
        private const val LONGEST_BUSY_WAIT_MS = 32_000L
    }
}
