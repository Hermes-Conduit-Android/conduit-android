package app.conduit.android.phone

import app.conduit.android.location.HostCall
import app.conduit.android.location.HostKeyConflict
import app.conduit.android.location.SealedHostClient
import app.conduit.android.location.SealedKeyStore
import app.conduit.android.location.SealingScheme
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.push.NotificationE2E
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.security.MessageDigest
import java.text.DateFormat
import java.time.Instant
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor

/** Persisted hashes and receipt bookkeeping; never stores calendar/contact content. */
@Serializable
data class PhoneSyncState(
    val deviceId: String = newPhoneId(),
    val destination: PhoneSyncDestination? = null,
    val generation: String? = null,
    val fingerprint: String? = null,
    val eventHashes: Map<String, String> = emptyMap(),
    val reminderHashes: Map<String, String> = emptyMap(),
    val calendarsHash: String? = null,
    val statusHash: String? = null,
    val statusSentAtMs: Long? = null,
    val focusHash: String? = null,
    val alarmsHash: String? = null,
    val contactsHash: String? = null,
    val shortcutsHash: String? = null,
    val lastFullSyncMs: Long? = null,
    val frameHash: String? = null,
    val lastIngestMs: Long? = null,
    val lastSyncMs: Long? = null,
    val lastAttemptMs: Long? = null,
    val pause: PhoneSyncPause? = null,
    val unreported: List<PhoneChangeResult> = emptyList(),
    val answered: Map<String, PhoneChangeResult> = emptyMap(),
) {
    fun startOver(keepingDevice: Boolean = true): PhoneSyncState =
        PhoneSyncState(deviceId = if (keepingDevice) deviceId else newPhoneId())

    fun forgetSent(): PhoneSyncState = copy(
        eventHashes = emptyMap(), reminderHashes = emptyMap(), calendarsHash = null, statusHash = null,
        statusSentAtMs = null, focusHash = null, alarmsHash = null, contactsHash = null, shortcutsHash = null,
        lastFullSyncMs = null, fingerprint = null, frameHash = null, lastIngestMs = null,
    )

    companion object {
        const val STORAGE_KEY = "phone.state.v1"
    }
}

/** Sealed phone-sync engine matching iOS `PhoneSyncEngine.swift` (`conduit-phone-v1`). */
class PhoneSyncEngine(
    private val keys: SealedKeyStore,
    private val host: HostCall,
    val calendarSource: PhoneCalendarSource = PhoneCalendarSource.Empty,
    val statusSource: PhoneStatusSource,
    val alarmSource: PhoneAlarmSource,
    val contactsSource: PhoneContactsSource,
    val shortcutRunner: PhoneShortcutRunning,
    private val focusProvider: () -> PhoneFocusSnapshot?,
    private val deviceName: String,
    initialPreferences: PhoneSyncPreferences = PhoneSyncPreferences(),
    initialState: PhoneSyncState = PhoneSyncState(),
    initialPeople: List<PhonePerson> = emptyList(),
    private val onPreferences: (PhoneSyncPreferences) -> Unit = {},
    private val onState: (PhoneSyncState) -> Unit = {},
    private val onPeople: (List<PhonePerson>) -> Unit = {},
    private val onPromptsChanged: () -> Unit = {},
    private val asyncScope: CoroutineScope? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val zoneId: () -> ZoneId = ZoneId::systemDefault,
) {
    sealed interface Outcome {
        data object Synced : Outcome
        data object Unfinished : Outcome
        data class Paused(val pause: PhoneSyncPause) : Outcome
        data object Off : Outcome
        data class Failed(val message: String) : Outcome
    }

    data class DiffSection(val upsert: List<JsonObject>, val delete: List<String>, val hashes: Map<String, String>)
    private data class CardApproval(val kind: PhoneChange.Kind, val untilMs: Long)
    private data class ShortcutAsker(val deviceId: String, val turnOffs: Int, val destination: PhoneSyncDestination?)

    private val syncMutex = Mutex()
    private val stateLock = Any()
    @Volatile var preferences: PhoneSyncPreferences = initialPreferences; private set
    @Volatile var state: PhoneSyncState = initialState; private set
    @Volatile var people: List<PhonePerson> = initialPeople; private set
    @Volatile var peopleProblems: Map<String, PhonePersonProblem> = emptyMap(); private set
    @Volatile var prompts: List<PhoneChangePrompt> = emptyList(); private set
    @Volatile var autoAdded: PhoneAutoAdded? = null; private set
    @Volatile var lastError: String? = null; private set
    var onRanWithoutAsking: (suspend () -> Unit)? = null

    @Volatile private var turnOffs = 0
    val sharingSession: Int get() = turnOffs
    @Volatile private var statusAsked = false
    private val applying = ConcurrentHashMap.newKeySet<String>()
    private val approvedOnCard = mutableMapOf<String, CardApproval>()

    fun savePreferences(next: PhoneSyncPreferences) {
        synchronized(stateLock) { preferences = next }
        onPreferences(next); onPromptsChanged()
    }

    fun savePeople(next: List<PhonePerson>) {
        val kept = next.take(PhonePerson.MAXIMUM)
        synchronized(stateLock) {
            people = kept
            peopleProblems = peopleProblems.filterKeys { id -> kept.any { it.id == id } }
        }
        onPeople(kept); onPromptsChanged()
    }

    fun sendStatusOnNextPass() { statusAsked = true }
    fun dismissAutoAdded() { synchronized(stateLock) { autoAdded = null }; onPromptsChanged() }
    fun note(pause: PhoneSyncPause?) { mutateState { if (it.pause == pause) it else it.copy(pause = pause) } }

    fun clearTransientUi() {
        synchronized(stateLock) { prompts = emptyList(); autoAdded = null; approvedOnCard.clear() }
        onPromptsChanged()
    }

    suspend fun refreshPeople() {
        val access = contactsSource.access
        if (!access.canRead || people.isEmpty()) { peopleProblems = emptyMap(); return }
        val missing = people.filter { it.contactId == null }.map { it.id }.toSet()
        val found = if (missing.isEmpty()) emptyMap() else contactsSource.identifiers(missing)
        val reads = contactsSource.read(people.mapNotNull { it.contactId ?: found?.get(it.id) })
        val (refreshed, problems) = PhonePeopleStore.refreshed(people, reads, found)
        if (refreshed != people) savePeople(refreshed)
        peopleProblems = problems
        onPromptsChanged()
    }

    suspend fun sync(keepaliveMs: Long = DEFAULT_KEEPALIVE_MS): Outcome {
        var ranAutoShortcut = false
        val outcome = syncMutex.withLock {
            val startTurnOffs = turnOffs
            val prefs = preferences
            val dest = prefs.destination ?: return@withLock Outcome.Off
            if (!prefs.isOn) return@withLock Outcome.Off
            if (state.destination != dest) {
                keys.clear()
                mutateState { it.startOver().copy(destination = dest) }
            }
            mutateState { it.copy(lastAttemptMs = now(), pause = null) }
            lastError = null
            try {
                val (key, hostPending) = ensureKey(startTurnOffs) ?: return@withLock Outcome.Off
                if (turnOffs != startTurnOffs) return@withLock Outcome.Off
                val pending = upload(prefs, key, hostPending, keepaliveMs, startTurnOffs)
                if (turnOffs != startTurnOffs) return@withLock Outcome.Off
                if (pending > 0 || state.unreported.isNotEmpty() || prompts.isNotEmpty()) {
                    ranAutoShortcut = exchange(key, startTurnOffs)
                }
                if (turnOffs != startTurnOffs) return@withLock Outcome.Off
                mutateState { it.copy(lastSyncMs = now()) }
                Outcome.Synced
            } catch (e: CancellationException) {
                throw e
            } catch (e: DashboardHttpException) {
                if (turnOffs != startTurnOffs) Outcome.Off else handleHttpError(e)
            } catch (t: Throwable) {
                if (turnOffs != startTurnOffs) return@withLock Outcome.Off
                val msg = t.message ?: "Phone sync failed."
                lastError = msg; onPromptsChanged()
                Outcome.Failed(msg)
            }
        }
        if (ranAutoShortcut) onRanWithoutAsking?.invoke()
        return outcome
    }

    private fun handleHttpError(e: DashboardHttpException): Outcome {
        fun pause(p: PhoneSyncPause) = Outcome.Paused(p).also { mutateState { it.copy(pause = p) } }
        return when {
            e.status == 401 || e.status == 403 -> pause(PhoneSyncPause.SignInRequired)
            e.status == 404 -> pause(SealedHostClient.pluginOffRemedy(e.detail)?.let(PhoneSyncPause::PluginOff) ?: PhoneSyncPause.PluginMissing)
            e.status == 409 && HostKeyConflict.isKeyLoss(e.detail) -> {
                keys.clear(); mutateState { it.forgetSent() }; lastError = e.detail; Outcome.Unfinished
            }
            e.status == 409 && HostKeyConflict.isNewerPluginStore(e.detail) -> pause(PhoneSyncPause.PluginMissing)
            e.status == 400 || e.status == 409 || e.status == 413 -> pause(PhoneSyncPause.Refused(e.detail))
            else -> (e.detail.ifBlank { e.message ?: "HTTP ${e.status}" }).let { lastError = it; Outcome.Failed(it) }
        }
    }

    private suspend fun ensureKey(startTurnOffs: Int): Pair<SealingScheme.SessionKey, Int?>? {
        val status = host.call("GET", "$BASE/status", listOf("device_id" to state.deviceId), null)
        if (turnOffs != startTurnOffs) return null
        val generation = status.str("generation")
        val device = status["device"] as? JsonObject
        if (generation != null && state.generation != null && state.generation != generation) mutateState { it.forgetSent() }
        keys.load()?.takeIf { it.deviceId == state.deviceId && it.kid == device?.str("kid") }?.let { existing ->
            if (generation != null && generation != state.generation) mutateState { it.copy(generation = generation) }
            return existing to device?.int("pending")
        }
        val deviceKeys = PhoneCrypto.scheme.newDeviceKeys()
        val answer = host.call("POST", "$BASE/key", emptyList(), buildJsonObject {
            put("device_id", state.deviceId)
            put("device_name", deviceName)
            put("public_key", NotificationE2E.base64Url(deviceKeys.publicKey))
        })
        if (turnOffs != startTurnOffs) return null
        val hostPublic = answer.str("host_public_key")
        val kid = answer.str("kid")
        if (hostPublic == null || kid == null) throw IOException("The host didn't return a key.")
        val agreed = PhoneCrypto.scheme.agree(deviceKeys, state.deviceId, hostPublic, kid)
        if (turnOffs != startTurnOffs) return null
        keys.save(agreed)
        mutateState { it.forgetSent().copy(generation = answer.str("generation") ?: generation) }
        return agreed to null
    }

    private suspend fun upload(
        prefs: PhoneSyncPreferences,
        key: SealingScheme.SessionKey,
        hostPending: Int?,
        keepaliveMs: Long,
        startTurnOffs: Int,
    ): Int {
        val currentNow = now()
        val zone = zoneId()
        val full = state.fingerprint != prefs.fingerprint ||
            state.lastFullSyncMs == null || (currentNow - state.lastFullSyncMs!!) > PhoneSyncLimits.FULL_SYNC_INTERVAL_MS
        val batch = linkedMapOf<String, JsonElement>(
            "sent_at" to JsonPrimitive(PhoneDates.format(currentNow, zone)),
            "time_zone" to JsonPrimitive(zone.id),
            "sharing" to effectiveSharing(
                preferences = prefs,
                calendarAccess = calendarSource.eventAccess,
                remindersAuthorized = calendarSource.remindersAuthorized,
                alarmsAuthorized = alarmSource.authorized,
                contactsEditable = contactsSource.access.canWrite,
            ),
        )
        suspend fun putSection(keyName: String, enabled: Boolean, prev: String?, build: suspend () -> JsonElement?): String? {
            if (!enabled) return null
            val el = build() ?: return prev
            val hash = hashJson(el)
            if (full || hash != prev) batch[keyName] = el
            return hash
        }
        fun putDiff(keyName: String, items: List<JsonObject>, sent: Map<String, String>, limit: Int, extra: Map<String, JsonElement> = emptyMap()): Map<String, String> {
            val sec = diff(items, sent, full, truncated = items.size >= limit)
            if (full || sec.upsert.isNotEmpty() || sec.delete.isNotEmpty()) {
                batch[keyName] = JsonObject(extra + mapOf(
                    "full" to JsonPrimitive(full), "upsert" to JsonArray(sec.upsert), "delete" to JsonArray(sec.delete.map(::JsonPrimitive)),
                ))
            }
            return sec.hashes
        }

        val readsEvents = prefs.calendar.reads && calendarSource.eventAccess == PhoneCalendarAccess.FULL
        val readsReminders = prefs.reminders && calendarSource.remindersAuthorized
        val calendars = calendarSource.calendars(readsEvents, readsReminders)
        val newCalendarsHash = putSection("calendars", calendars.isNotEmpty() || state.calendarsHash != null, state.calendarsHash) { JsonArray(calendars) }

        val (windowFrom, windowTo) = calendarWindow(currentNow, zone, prefs.window)
        val newEventHashes = if (readsEvents) putDiff(
            "events",
            calendarSource.events(windowFrom, windowTo, prefs.hiddenCalendars, prefs.details, prefs.details && prefs.attendeeEmails, PhoneSyncLimits.MAX_EVENTS),
            state.eventHashes, PhoneSyncLimits.MAX_EVENTS,
            mapOf("from" to JsonPrimitive(PhoneDates.format(windowFrom, zone)), "to" to JsonPrimitive(PhoneDates.format(windowTo, zone))),
        ) else emptyMap()
        val newReminderHashes = if (readsReminders) putDiff(
            "reminders",
            calendarSource.reminders(prefs.hiddenCalendars, prefs.details, currentNow - PhoneSyncLimits.COMPLETED_REMINDER_DAYS * 86_400_000L, PhoneSyncLimits.MAX_REMINDERS),
            state.reminderHashes, PhoneSyncLimits.MAX_REMINDERS,
        ) else emptyMap()

        var newStatusHash = state.statusHash
        var statusSent = false
        if (prefs.status) {
            val rawStatus = statusSource.snapshot(currentNow)
            val hash = hashJson(comparableStatus(rawStatus))
            val stale = state.statusSentAtMs == null || (currentNow - state.statusSentAtMs!!) > PhoneSyncLimits.STATUS_REFRESH_MS
            if (full || statusAsked || hash != state.statusHash || stale) {
                batch["status"] = JsonObject(rawStatus + ("at" to JsonPrimitive(PhoneDates.format(currentNow, zone))))
                newStatusHash = hash
                statusSent = true
            }
        } else newStatusHash = null

        var newFocusHash = state.focusHash
        if (prefs.focus) {
            val focusJson = focusProvider()?.toWireJson(zone)
            if (focusJson != null) {
                val hash = hashJson(JsonObject(focusJson.filterKeys { it != "at" }))
                if (full || hash != state.focusHash) {
                    batch["focus"] = focusJson
                    newFocusHash = hash
                }
            }
        } else newFocusHash = null

        val newAlarmsHash = putSection("alarms", prefs.alarms && alarmSource.authorized, state.alarmsHash) { alarmSource.alarms(currentNow, zone)?.let(::JsonArray) }
        val newContactsHash = putSection("contacts", prefs.contacts, state.contactsHash) { refreshPeople(); JsonArray(people.map(PhonePerson::toWireJson)) }
        val newShortcutsHash = putSection("shortcuts", prefs.shortcuts, state.shortcutsHash) { JsonArray(prefs.shortcutList.map(PhoneShortcut::toWireJson)) }

        if (turnOffs != startTurnOffs) return 0
        val batchObj = JsonObject(batch)
        val frameHash = hashJson(frameOf(batchObj))
        val shouldSend = carriesNews(batchObj) || frameHash != state.frameHash || hostPending == null ||
            state.lastIngestMs == null || (currentNow - state.lastIngestMs!!) >= keepaliveMs
        var pending = hostPending ?: 0
        if (shouldSend) {
            if (frameHash != state.frameHash && state.frameHash != null) mutateState { it.copy(frameHash = null) }
            for (part in parts(batchObj, PhoneSyncLimits.BATCH_ITEMS, PhoneSyncLimits.BATCH_BYTES)) {
                if (turnOffs != startTurnOffs) return 0
                val batchId = newPhoneId()
                val plaintext = canonicalJson(JsonObject(part + ("batch_id" to JsonPrimitive(batchId)))).toByteArray()
                pending = host.call("POST", "$BASE/ingest", emptyList(), PhoneCrypto.scheme.envelope(plaintext, key, batchId, state.deviceId)).int("pending") ?: 0
            }
            if (turnOffs != startTurnOffs) return 0
            mutateState { it.copy(frameHash = frameHash, lastIngestMs = currentNow) }
        }
        if (turnOffs != startTurnOffs) return 0
        mutateState {
            it.copy(
                eventHashes = newEventHashes, reminderHashes = newReminderHashes, calendarsHash = newCalendarsHash,
                statusHash = newStatusHash, statusSentAtMs = if (statusSent) currentNow else it.statusSentAtMs,
                focusHash = newFocusHash, alarmsHash = newAlarmsHash, contactsHash = newContactsHash, shortcutsHash = newShortcutsHash,
                fingerprint = prefs.fingerprint, lastFullSyncMs = if (full) currentNow else it.lastFullSyncMs,
            )
        }
        if (statusSent) statusAsked = false
        return pending
    }

    /** Exchanges outcomes for waiting changes; follows up once if immediate outcomes were produced. */
    private suspend fun exchange(key: SealingScheme.SessionKey, startTurnOffs: Int, depth: Int = 0): Boolean {
        val callId = newPhoneId()
        val reporting = synchronized(stateLock) { state.unreported.toList() }
        val payload = buildJsonObject { put("call_id", callId); put("results", PhoneChangeResult.toWireJsonList(reporting)) }
        val envelope = PhoneCrypto.exchangeEnvelope(canonicalJson(payload).toByteArray(), "changes", key, state.deviceId, callId)
        val opened = PhoneCrypto.openExchangeAnswer(host.call("POST", "$BASE/exchange", emptyList(), envelope), "changes", key, state.deviceId, callId)
            ?: throw SealingScheme.Failure("malformed exchange answer")
        val json = runCatching { Json.parseToJsonElement(String(opened)) as? JsonObject }.getOrNull()
            ?: throw SealingScheme.Failure("malformed exchange answer")
        if (json.str("call_id") != callId) throw SealingScheme.Failure("mismatched exchange call_id")
        if (turnOffs != startTurnOffs) return false

        val changes = (json["changes"] as? JsonArray)?.mapNotNull(PhoneChange::fromJson).orEmpty()
        val waitingIds = changes.map { it.id }.toSet()
        mutateState { cur ->
            val rem = cur.unreported.filterNot { it in reporting }
            cur.copy(unreported = rem, answered = cur.answered.filter { (k, v) -> k in waitingIds || v in rem })
        }

        fun queueUnreported(r: PhoneChangeResult) = mutateState { cur ->
            if (r in cur.unreported) cur else cur.copy(unreported = cur.unreported + r)
        }
        var ranAutoShortcut = false
        val fresh = mutableListOf<PhoneChangePrompt>()
        for (change in changes) {
            if (turnOffs != startTurnOffs) return false
            if (change.id in applying) continue
            state.answered[change.id]?.let { queueUnreported(it); continue }
            if (!preferences.allows(change.kind)) {
                queueUnreported(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.FAILED, note = refusalNote(change.kind)))
                continue
            }
            if (change.kind == PhoneChange.Kind.RUN_SHORTCUT && change.fields.shortcut?.let(preferences::listedShortcut) == null) {
                record(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.FAILED, note = "The user doesn't let Hermes run a shortcut by that name any more"))
                continue
            }
            val approved = synchronized(stateLock) { approvedOnCard.remove(change.id) }
            when {
                approved != null && approved.untilMs > now() && approved.kind == change.kind -> applyNow(change, auto = false)
                change.auto && change.kind.addsWithoutAsking && preferences.autoAdd -> applyNow(change, auto = true)
                change.kind == PhoneChange.Kind.RUN_SHORTCUT && change.auto && preferences.effectiveShortcutsAuto && shortcutRunner.canRun -> {
                    val scope = asyncScope
                    if (scope != null) {
                        applying.add(change.id)
                        scope.launch { applyNow(change, auto = true, alreadyClaimed = true); onRanWithoutAsking?.invoke() }
                    } else {
                        applyNow(change, auto = true)
                        ranAutoShortcut = true
                    }
                }
                else -> fresh += PhoneChangePrompt(change, calendarTitle(change), alarmTitle(change), personName(change))
            }
        }
        val t = now()
        synchronized(stateLock) {
            prompts = fresh.filter { p -> approvedOnCard[p.id]?.let { it.kind != p.change.kind || it.untilMs <= t } ?: true }
        }
        onPromptsChanged()
        // Report immediate outcomes (auto-added alarms/timers, card approvals, refusals) in the same sync pass.
        if (depth < 2 && turnOffs == startTurnOffs && state.unreported.isNotEmpty()) {
            ranAutoShortcut = exchange(key, startTurnOffs, depth + 1) || ranAutoShortcut
        }
        return ranAutoShortcut
    }

    suspend fun approveFromCard(changeId: String, kind: PhoneChange.Kind, sharing: Int) {
        if (kind !in PULSE_CARD_KINDS || sharing != turnOffs) return
        val t = now()
        val existing = synchronized(stateLock) {
            approvedOnCard.entries.removeAll { it.value.untilMs <= t }
            prompts.firstOrNull { it.id == changeId } ?: run {
                approvedOnCard[changeId] = CardApproval(kind, t + CARD_APPROVAL_WINDOW_MS)
                null
            }
        }
        if (existing != null && existing.change.kind == kind) answer(existing, approve = true)
    }

    suspend fun answer(prompt: PhoneChangePrompt, approve: Boolean) {
        synchronized(stateLock) { prompts = prompts.filterNot { it.id == prompt.id } }
        onPromptsChanged()
        if (approve) applyNow(prompt.change, auto = false)
        else record(PhoneChangeResult(prompt.id, PhoneChangeResult.Outcome.DISMISSED))
    }

    suspend fun undoAutoAdded() {
        val added = synchronized(stateLock) { autoAdded.also { autoAdded = null } } ?: return
        onPromptsChanged()
        try {
            if (added.isAlarm) alarmSource.cancel(added.itemId) else calendarSource.removeAdded(added.itemId, added.isEvent)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            lastError = t.message; onPromptsChanged()
        }
    }

    /** Immediately wipes local key, preferences, prompts, and sync state when a dashboard is removed. */
    fun clearForForgottenDashboard() {
        val cleared = PhoneSyncPreferences()
        synchronized(stateLock) {
            turnOffs += 1
            prompts = emptyList(); approvedOnCard.clear(); autoAdded = null
            preferences = cleared
        }
        onPreferences(cleared)
        keys.clear()
        mutateState { it.startOver(keepingDevice = false) }
        onPromptsChanged()
    }

    suspend fun turnOff(deleteFromHost: Boolean, wipeCall: (suspend (deviceId: String) -> Unit)? = null): Boolean {
        synchronized(stateLock) {
            turnOffs += 1
            prompts = emptyList(); approvedOnCard.clear(); autoAdded = null
        }
        onPromptsChanged()
        return syncMutex.withLock {
            val deviceIdToWipe = synchronized(stateLock) { state.deviceId }
            keys.clear()
            var deleted = false
            if (deleteFromHost) {
                try {
                    if (wipeCall != null) wipeCall(deviceIdToWipe)
                    else host.call("POST", "$BASE/wipe", emptyList(), buildJsonObject { put("device_id", deviceIdToWipe) })
                    deleted = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DashboardHttpException) {
                    if (e.status == 404 && SealedHostClient.pluginOffRemedy(e.detail) == null) deleted = true
                    else lastError = e.detail.ifBlank { e.message }
                } catch (t: Throwable) {
                    lastError = t.message
                }
            }
            mutateState { it.startOver() }
            onPromptsChanged()
            deleted
        }
    }

    private suspend fun applyNow(change: PhoneChange, auto: Boolean, alreadyClaimed: Boolean = false) {
        if (state.answered[change.id] != null) { if (alreadyClaimed) applying.remove(change.id); return }
        if (!alreadyClaimed && !applying.add(change.id)) return
        try {
            if (!preferences.allows(change.kind)) {
                record(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.FAILED, note = refusalNote(change.kind)))
                return
            }
            when {
                change.kind.isAlarm -> applyAlarm(change, auto)
                change.kind == PhoneChange.Kind.RUN_SHORTCUT -> applyShortcut(change)
                change.kind.isContact -> applyContact(change)
                else -> applyCalendarOrReminder(change, auto)
            }
        } finally {
            applying.remove(change.id)
        }
    }

    private suspend inline fun runChange(change: PhoneChange, auto: Boolean, fallback: String, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val msg = t.message ?: fallback
            record(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.FAILED, note = msg))
            if (!auto) lastError = msg
            onPromptsChanged()
        }
    }

    private suspend fun applyCalendarOrReminder(change: PhoneChange, auto: Boolean) = runChange(change, auto, "Change failed") {
        val (fromMs, toMs) = calendarWindow(now(), zoneId(), preferences.window)
        val itemId = calendarSource.apply(change, fromMs, toMs)
        record(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.APPLIED, itemId = itemId))
        if (change.kind.isAddition && itemId != null) {
            if (change.kind.isEvent) mutateState { if (itemId in it.eventHashes) it else it.copy(eventHashes = it.eventHashes + (itemId to "")) }
            else mutateState { if (itemId in it.reminderHashes) it else it.copy(reminderHashes = it.reminderHashes + (itemId to "")) }
        }
        if (auto && itemId != null) {
            synchronized(stateLock) {
                autoAdded = PhoneAutoAdded(change.id, itemId, change.fields.title.orEmpty(), calendarSource.calendarTitle(change.fields.calendarId ?: change.fields.listId, change.kind.isEvent), change.kind.isEvent)
            }
            onPromptsChanged()
        }
    }

    private suspend fun applyAlarm(change: PhoneChange, auto: Boolean) = runChange(change, auto, "Alarm failed") {
        val alarmId = alarmSource.apply(change, now())
        record(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.APPLIED, itemId = alarmId))
        if (auto) {
            synchronized(stateLock) {
                autoAdded = PhoneAutoAdded(change.id, alarmId, alarmSummaryText(change.fields, change.kind), isAlarm = true)
            }
            onPromptsChanged()
        }
    }

    private suspend fun applyShortcut(change: PhoneChange) {
        val listed = change.fields.shortcut?.let(preferences::listedShortcut) ?: run {
            record(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.FAILED, note = "The user doesn't let Hermes run a shortcut by that name any more"))
            return
        }
        val asker = ShortcutAsker(state.deviceId, turnOffs, preferences.destination)
        try {
            val output = shortcutRunner.run(listed, change.fields.input)
            if (stillAsked(asker)) record(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.APPLIED, result = output?.take(PhoneChangeResult.RESULT_CHARS)))
        } catch (e: CancellationException) {
            throw e
        } catch (_: PhoneShortcutError.Cancelled) {
            if (stillAsked(asker)) record(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.DISMISSED, note = "The user cancelled the shortcut"))
        } catch (_: PhoneShortcutError.NotOnScreen) {
            return // Leave unanswered so the card comes back on the next exchange.
        } catch (t: Throwable) {
            if (!stillAsked(asker)) return
            val note = shortcutNote(t)
            record(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.FAILED, note = note))
            lastError = t.message ?: note; onPromptsChanged()
        }
    }

    private fun stillAsked(a: ShortcutAsker): Boolean =
        state.deviceId == a.deviceId && turnOffs == a.turnOffs && preferences.destination == a.destination && preferences.shortcuts

    private suspend fun applyContact(change: PhoneChange) {
        var person: PhonePerson? = null
        var contactId: String? = null
        if (change.kind != PhoneChange.Kind.ADD_CONTACT) {
            person = change.contactId?.let { id -> people.firstOrNull { it.id == id } } ?: run {
                record(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.FAILED, note = "That person isn't among the people the user picked any more"))
                return
            }
            contactId = person.contactId ?: if (contactsSource.access.canRead) contactsSource.identifiers(setOf(person.id))?.get(person.id) else null
        }
        runChange(change, auto = false, fallback = "Contact update failed") {
            val identifier = contactsSource.applyChange(change, contactId)
            when (change.kind) {
                PhoneChange.Kind.ADD_CONTACT -> {
                    val edit = change.fields.contact
                    val base = (contactsSource.read(listOf(identifier))[identifier] as? PhoneContactRead.Person)?.person ?: PhonePerson(
                        id = PhonePerson.idForContact(identifier),
                        name = change.fields.personName ?: listOfNotNull(edit?.givenName, edit?.familyName).joinToString(" ").ifEmpty { edit?.organization ?: "Contact" },
                        nickname = edit?.nickname, organization = edit?.organization,
                        phones = edit?.phones.orEmpty(), emails = edit?.emails.orEmpty(), birthday = edit?.birthday,
                    )
                    val added = base.copy(contactId = identifier, relation = edit?.relation)
                    savePeople(PhonePeopleStore.merging(listOf(added), people))
                    record(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.APPLIED, itemId = added.id))
                }
                PhoneChange.Kind.DELETE_CONTACT -> {
                    savePeople(people.filterNot { it.id == person?.id })
                    record(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.APPLIED, itemId = person?.id))
                }
                else -> {
                    change.fields.contact?.relation?.let { rel ->
                        if (person != null) savePeople(people.map { if (it.id == person.id) it.copy(relation = rel) else it })
                    }
                    refreshPeople()
                    record(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.APPLIED, itemId = person?.id))
                }
            }
        }
    }

    private fun calendarTitle(c: PhoneChange): String? =
        if (c.kind.isAlarm || c.kind == PhoneChange.Kind.RUN_SHORTCUT || c.kind.isContact || c.kind == PhoneChange.Kind.SEND_PHOTO) null
        else calendarSource.calendarTitle(c.fields.calendarId ?: c.fields.listId, c.kind.isEvent)

    private fun personName(c: PhoneChange): String? =
        if (!c.kind.isContact || c.kind == PhoneChange.Kind.ADD_CONTACT) null else people.firstOrNull { it.id == c.contactId }?.name

    private fun alarmTitle(c: PhoneChange): String? {
        if (c.kind != PhoneChange.Kind.CANCEL_ALARM) return null
        val id = c.alarmId?.lowercase(Locale.ROOT) ?: return null
        val alarm = alarmSource.alarms(now(), zoneId())?.firstOrNull { it.str("id")?.lowercase(Locale.ROOT) == id } ?: return null
        val ring = alarm.str("fires_at")?.let(PhoneDates::parse)?.let(::formatDisplayDateTime)
        return listOfNotNull(alarm.str("label"), ring).takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    private fun alarmSummaryText(f: PhoneChangeFields, kind: PhoneChange.Kind): String = buildList {
        f.label?.let(::add)
        when {
            kind == PhoneChange.Kind.SET_TIMER && f.seconds != null -> add(formatDurationShort(f.seconds))
            f.atMs != null -> add(formatDisplayDateTime(f.atMs))
            f.time != null -> add(f.time.text)
        }
    }.ifEmpty { listOf(if (kind == PhoneChange.Kind.SET_TIMER) "Timer" else "Alarm") }.joinToString(" · ")

    private fun formatDisplayDateTime(epochMs: Long): String =
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(epochMs))

    private fun record(result: PhoneChangeResult) = mutateState { cur ->
        cur.copy(
            answered = cur.answered + (result.id to result),
            unreported = if (result in cur.unreported) cur.unreported else cur.unreported + result,
        )
    }

    private fun mutateState(transform: (PhoneSyncState) -> PhoneSyncState) {
        val updated = synchronized(stateLock) {
            val next = transform(state)
            if (next == state) return
            state = next
            next
        }
        onState(updated)
    }

    companion object {
        const val BASE = "/api/plugins/conduit_push/phone"
        const val DEFAULT_KEEPALIVE_MS = 3L * 3600L * 1000L
        const val CARD_APPROVAL_WINDOW_MS = 15L * 60L * 1000L
        val PULSE_CARD_KINDS = setOf(PhoneChange.Kind.ADD_EVENT, PhoneChange.Kind.ADD_REMINDER, PhoneChange.Kind.DELETE_EVENT, PhoneChange.Kind.DELETE_REMINDER)
        private val FRAME_KEYS = setOf("sent_at", "time_zone", "sharing", "batch_id")

        fun calendarWindow(nowMs: Long, zoneId: ZoneId, window: PhoneCalendarWindow): Pair<Long, Long> {
            val today = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
            return today.minusDays(PhoneCalendarWindow.PAST_DAYS.toLong()).atStartOfDay(zoneId).toInstant().toEpochMilli() to
                today.plusDays((window.days + 1).toLong()).atStartOfDay(zoneId).toInstant().toEpochMilli()
        }

        /** Drops `at` and rounds battery down to 5% buckets above 0.20 (exact at or below 0.20). */
        fun comparableStatus(status: JsonObject): JsonObject = buildJsonObject {
            for ((k, v) in status) {
                if (k == "at") continue
                val level = if (k == "battery") (v as? JsonPrimitive)?.doubleOrNull else null
                if (level != null && level > 0.20) put(k, floor(level * 20.0) / 20.0) else put(k, v)
            }
        }

        fun effectiveSharing(
            preferences: PhoneSyncPreferences,
            calendarAccess: PhoneCalendarAccess,
            remindersAuthorized: Boolean,
            alarmsAuthorized: Boolean = false,
            photosAuthorized: Boolean = false,
            contactsEditable: Boolean = false,
        ): JsonObject {
            val base = preferences.sharingJson().toMutableMap()
            val r = preferences.calendar.reads && calendarAccess.reads
            val a = preferences.calendar.adds && calendarAccess.adds
            val cal = when { r && a -> PhoneCalendarAccess.FULL; r -> PhoneCalendarAccess.READ_ONLY; a -> PhoneCalendarAccess.WRITE_ONLY; else -> PhoneCalendarAccess.OFF }
            base["calendar"] = JsonPrimitive(if (cal == PhoneCalendarAccess.READ_ONLY) PhoneCalendarAccess.FULL.wire else cal.wire)
            base["calendar_read_only"] = JsonPrimitive(cal == PhoneCalendarAccess.READ_ONLY)
            if (!cal.reads) base["attendee_emails"] = JsonPrimitive(false)
            val reminders = preferences.reminders && remindersAuthorized
            base["reminders"] = JsonPrimitive(reminders)
            base["reminders_read_only"] = JsonPrimitive(reminders && preferences.remindersReadOnly)
            if (!cal.reads && !reminders) base["details"] = JsonPrimitive(false)
            base["alarms"] = JsonPrimitive(preferences.alarms && alarmsAuthorized)
            base["contacts_edit"] = JsonPrimitive(preferences.effectiveContactsEdit && contactsEditable)
            base["photos"] = JsonPrimitive(preferences.photos && photosAuthorized)
            return JsonObject(base)
        }

        fun diff(items: List<JsonObject>, sent: Map<String, String>, full: Boolean, truncated: Boolean = false): DiffSection {
            val hashes = linkedMapOf<String, String>()
            val upsert = mutableListOf<JsonObject>()
            for (item in items) {
                val id = item.str("id") ?: continue
                val hash = hashJson(item)
                hashes[id] = hash
                if (full || sent[id] != hash) upsert += item
            }
            return DiffSection(upsert, if (full || truncated) emptyList() else sent.keys.filter { it !in hashes }.sorted(), hashes)
        }

        fun frameOf(batch: JsonObject): JsonObject = JsonObject(batch.filterKeys { it == "time_zone" || it == "sharing" })
        fun carriesNews(batch: JsonObject): Boolean = batch.keys.any { it !in FRAME_KEYS }

        /** Splits a large batch into parts within [maxItems] and [maxBytes] (deletions first). */
        fun parts(batch: JsonObject, maxItems: Int, maxBytes: Int): List<JsonObject> {
            fun jsonSize(el: JsonElement) = canonicalJson(el).toByteArray().size
            val head = batch.toMutableMap()
            val later = batch.filterKeys { it in FRAME_KEYS }.toMutableMap()
            val entries = mutableListOf<Triple<String, String, JsonElement>>()
            val upserts = mutableListOf<Triple<String, String, JsonElement>>()
            for (sec in listOf("events", "reminders", "photos")) {
                val body = batch[sec] as? JsonObject ?: continue
                (body["delete"] as? JsonArray)?.forEach { entries += Triple(sec, "delete", it) }
                (body["upsert"] as? JsonArray)?.forEach { upserts += Triple(sec, "upsert", it) }
                head[sec] = JsonObject(body.toMutableMap().apply { put("upsert", JsonArray(emptyList())); if ("delete" in this) put("delete", JsonArray(emptyList())) })
                later[sec] = JsonObject(buildMap {
                    put("full", JsonPrimitive(false)); put("upsert", JsonArray(emptyList())); put("delete", JsonArray(emptyList()))
                    body["from"]?.let { put("from", it) }; body["to"]?.let { put("to", it) }
                })
            }
            var items = listOf("calendars", "alarms", "contacts", "shortcuts").sumOf { (head[it] as? JsonArray)?.size ?: 0 }
            var bytes = jsonSize(JsonObject(head))
            var base = head
            var taken = linkedMapOf<String, MutableMap<String, MutableList<JsonElement>>>()
            val result = mutableListOf<JsonObject>()
            fun close() {
                val part = base.toMutableMap()
                for ((sec, lists) in taken) {
                    val body = (part[sec] as? JsonObject)?.toMutableMap() ?: linkedMapOf()
                    lists.forEach { (k, v) -> body[k] = JsonArray(v) }
                    part[sec] = JsonObject(body)
                }
                result += JsonObject(if (result.isNotEmpty()) part.filterKeys { it in FRAME_KEYS || it in taken } else part)
            }
            for ((sec, listName, item) in entries + upserts) {
                val itemBytes = jsonSize(item) + 1
                if (!(result.isNotEmpty() && taken.isEmpty()) && (items + 1 > maxItems || bytes + itemBytes > maxBytes)) {
                    close(); base = later; taken = linkedMapOf(); items = 0; bytes = jsonSize(JsonObject(later))
                }
                taken.getOrPut(sec) { linkedMapOf() }.getOrPut(listName) { mutableListOf() }.add(item)
                items++; bytes += itemBytes
            }
            close()
            return result
        }

        fun refusalNote(kind: PhoneChange.Kind): String = when {
            kind.isAlarm -> "The user doesn't let Hermes set alarms on this phone"
            kind == PhoneChange.Kind.RUN_SHORTCUT -> "The user doesn't let Hermes run shortcuts on this phone"
            kind.isContact -> "The user doesn't let Hermes change their contacts"
            kind == PhoneChange.Kind.SEND_PHOTO -> "The user doesn't share their photos with Hermes on this phone"
            kind.isEvent -> "The user doesn't let Hermes make this change to their calendar (read-only or not shared)"
            else -> "The user doesn't let Hermes change their reminders (read-only or not shared)"
        }

        fun shortcutNote(error: Throwable): String = when (error) {
            is PhoneShortcutError.CouldNotOpen -> "The automation couldn't be opened"
            is PhoneShortcutError.Failed -> error.detail?.takeIf { it.isNotBlank() }?.let { "The shortcut stopped with an error: $it" } ?: "The shortcut stopped with an error"
            is PhoneShortcutError.NoAnswer -> "The automation didn't report a result in time"
            is PhoneShortcutError.Cancelled -> "The user cancelled the shortcut"
            is PhoneShortcutError.NotOnScreen -> "Conduit wasn't open, so Android wouldn't start the automation"
            else -> error.message ?: "The shortcut failed"
        }

        fun formatDurationShort(seconds: Int): String = buildList {
            if (seconds >= 3600) add("${seconds / 3600}h")
            if ((seconds % 3600) / 60 > 0) add("${(seconds % 3600) / 60}m")
            if (seconds % 60 > 0 || isEmpty()) add("${seconds % 60}s")
        }.joinToString(" ")

        fun hashJson(element: JsonElement): String =
            MessageDigest.getInstance("SHA-256").digest(canonicalJson(element).toByteArray()).joinToString("") { "%02x".format(it) }

        fun canonicalJson(element: JsonElement): String = when (element) {
            is JsonNull -> "null"
            is JsonPrimitive -> element.toString()
            is JsonArray -> element.joinToString(",", "[", "]") { canonicalJson(it) }
            is JsonObject -> element.entries.sortedBy { it.key }.joinToString(",", "{", "}") { (k, v) -> "${JsonPrimitive(k)}:${canonicalJson(v)}" }
        }
    }
}
