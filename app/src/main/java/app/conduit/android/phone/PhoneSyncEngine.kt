package app.conduit.android.phone

import app.conduit.android.location.HostCall
import app.conduit.android.location.HostKeyConflict
import app.conduit.android.location.LocationIds
import app.conduit.android.location.SealedHostClient
import app.conduit.android.location.SealedKeyStore
import app.conduit.android.location.SealingScheme
import app.conduit.android.location.int
import app.conduit.android.location.string
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.push.NotificationE2E
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import kotlin.math.floor

/** Persisted sync state (hashes and change receipts only — never calendar content). */
@Serializable
data class PhoneSyncState(
    val deviceId: String = LocationIds.hex(16),
    @Serializable(with = LocationBindingSerializer::class)
    val destination: PhoneSyncDestination? = null,
    val generation: String? = null,
    val fingerprint: String? = null,
    val eventHashes: Map<String, String> = emptyMap(),
    val reminderHashes: Map<String, String> = emptyMap(),
    val calendarsHash: String? = null,
    val statusHash: String? = null,
    val statusSentAtMillis: Long? = null,
    val focusHash: String? = null,
    val alarmsHash: String? = null,
    val contactsHash: String? = null,
    val shortcutsHash: String? = null,
    val lastFullSyncMillis: Long? = null,
    val frameHash: String? = null,
    val lastIngestMillis: Long? = null,
    val lastSyncMillis: Long? = null,
    val lastAttemptMillis: Long? = null,
    val pause: PhoneSyncPause? = null,
    val unreported: List<PhoneChangeResult> = emptyList(),
    val answered: Map<String, PhoneChangeResult> = emptyMap(),
) {
    fun startedOver(keepingDevice: Boolean = true): PhoneSyncState =
        PhoneSyncState(deviceId = if (keepingDevice) deviceId else LocationIds.hex(16))

    fun forgettingSent(): PhoneSyncState = PhoneSyncState(
        deviceId = deviceId, destination = destination, generation = generation,
        lastSyncMillis = lastSyncMillis, lastAttemptMillis = lastAttemptMillis,
        pause = pause, unreported = unreported, answered = answered,
    )

    fun toJson(): JsonObject = phoneStoreJson.encodeToJsonElement(this).jsonObject

    companion object {
        fun fromJson(value: JsonElement?): PhoneSyncState {
            val decoded = value?.let { runCatching { phoneStoreJson.decodeFromJsonElement<PhoneSyncState>(it) }.getOrNull() }
                ?: return PhoneSyncState()
            return if (LocationIds.isValidWireId(decoded.deviceId)) decoded else decoded.copy(deviceId = LocationIds.hex(16))
        }
    }
}

sealed interface PhoneSyncOutcome {
    data object Synced : PhoneSyncOutcome
    data object Unfinished : PhoneSyncOutcome
    data class Paused(val pause: PhoneSyncPause) : PhoneSyncOutcome
    data object Off : PhoneSyncOutcome
    data class Failed(val message: String) : PhoneSyncOutcome
}

/** Optional plug-in for non-calendar/reminder changes (alarms, contacts, shortcuts) so sibling branches extend cleanly. */
interface PhoneExtraChangeHandler {
    suspend fun apply(change: PhoneChange): PhoneChangeResult?
    fun alarmTitle(change: PhoneChange): String? = null
    fun personName(change: PhoneChange): String? = null
    suspend fun undoAlarm(itemId: String): Boolean = false
}

/** Core sealed phone sync engine (`conduit-phone-v1`, ported from iOS `PhoneSyncEngine.swift`). */
class PhoneSyncEngine(
    private val keys: SealedKeyStore,
    private val host: HostCall,
    val calendarSource: PhoneCalendarSource,
    private val deviceName: () -> String = { "Android" },
    initialPreferences: PhoneSyncPreferences = PhoneSyncPreferences(),
    initialState: PhoneSyncState = PhoneSyncState(),
    private val onPreferences: (PhoneSyncPreferences) -> Unit = {},
    private val onState: (PhoneSyncState) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val extraChangeHandler: PhoneExtraChangeHandler? = null,
    val statusSource: PhoneStatusSource = PhoneStatusSource.Empty,
    val alarmSource: PhoneAlarmSource = PhoneAlarmSource.Empty,
    val contactsSource: PhoneContactsSource = PhoneContactsSource.Empty,
    val shortcutRunner: PhoneShortcutRunning = PhoneShortcutRunning.Empty,
    private val focusProvider: () -> PhoneFocusSnapshot? = { null },
    initialPeople: List<PhonePerson> = emptyList(),
    private val onPeople: (List<PhonePerson>) -> Unit = {},
    private val asyncScope: CoroutineScope? = null,
) {
    data class Section(val upsert: List<JsonObject>, val delete: List<String>, val hashes: Map<String, String>)
    private data class CardApproval(val kind: PhoneChange.Kind, val untilMillis: Long)
    private data class ShortcutAsker(val deviceId: String, val turnOffs: Int, val destination: PhoneSyncDestination?)

    private val syncMutex = Mutex()
    private val stateLock = Any()
    private val applying = mutableSetOf<String>()
    private val approvedOnCard = mutableMapOf<String, CardApproval>()

    private val _preferences = MutableStateFlow(initialPreferences)
    val preferences: StateFlow<PhoneSyncPreferences> = _preferences.asStateFlow()
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<PhoneSyncState> = _state.asStateFlow()
    private val _people = MutableStateFlow(initialPeople)
    val people: StateFlow<List<PhonePerson>> = _people.asStateFlow()
    private val _peopleProblems = MutableStateFlow<Map<String, PhonePersonProblem>>(emptyMap())
    val peopleProblems: StateFlow<Map<String, PhonePersonProblem>> = _peopleProblems.asStateFlow()
    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()
    private val _prompts = MutableStateFlow<List<PhoneChangePrompt>>(emptyList())
    val prompts: StateFlow<List<PhoneChangePrompt>> = _prompts.asStateFlow()
    private val _autoAdded = MutableStateFlow<PhoneAutoAdded?>(null)
    val autoAdded: StateFlow<PhoneAutoAdded?> = _autoAdded.asStateFlow()
    private val _changeError = MutableStateFlow<PhoneChangeFailure?>(null)
    val changeError: StateFlow<PhoneChangeFailure?> = _changeError.asStateFlow()

    var onRanWithoutAsking: (suspend () -> Unit)? = null
    var deleteRefusedPluginOff: String? = null
        private set

    @Volatile
    private var turnOffs = 0
    val sharingSession: Int get() = turnOffs
    @Volatile
    private var statusAsked = false

    fun savePreferences(prefs: PhoneSyncPreferences) { _preferences.value = prefs; onPreferences(prefs) }
    fun dismissAutoAdded(added: PhoneAutoAdded? = null) { if (added == null || _autoAdded.value == added) _autoAdded.value = null }
    fun dismissChangeError(error: PhoneChangeFailure? = null) { if (error == null || _changeError.value == error) _changeError.value = null }
    fun sendStatusOnNextPass() { statusAsked = true }

    fun savePeople(next: List<PhonePerson>) {
        val kept = next.take(PhonePerson.MAXIMUM)
        synchronized(stateLock) {
            _people.value = kept
            _peopleProblems.value = _peopleProblems.value.filterKeys { id -> kept.any { it.id == id } }
        }
        onPeople(kept)
    }

    suspend fun refreshPeople() {
        val current = _people.value
        if (!contactsSource.access.canRead || current.isEmpty()) { _peopleProblems.value = emptyMap(); return }
        val missing = current.filter { it.contactId == null }.map { it.id }.toSet()
        val found = if (missing.isEmpty()) emptyMap() else contactsSource.identifiers(missing)
        val reads = contactsSource.read(current.mapNotNull { it.contactId ?: found?.get(it.id) })
        val (refreshed, problems) = PhonePeopleStore.refreshed(current, reads, found)
        if (refreshed != current) savePeople(refreshed)
        _peopleProblems.value = problems
    }

    /** Clears transient in-memory prompts/banners on sign-out without wiping stored dashboard binding. */
    fun clearActivePrompts() {
        synchronized(stateLock) {
            _prompts.value = emptyList()
            approvedOnCard.clear()
        }
        _autoAdded.value = null
        _changeError.value = null
    }

    /** Clears all local state and keys synchronously when the bound dashboard is forgotten. */
    fun forgetLocal() {
        synchronized(stateLock) {
            turnOffs += 1
            _prompts.value = emptyList()
            approvedOnCard.clear()
            _preferences.value = PhoneSyncPreferences()
            _state.value = PhoneSyncState()
        }
        _autoAdded.value = null
        _changeError.value = null
        _lastError.value = null
        deleteRefusedPluginOff = null
        keys.clear()
    }

    fun notePause(pause: PhoneSyncPause?) {
        if (pause == PhoneSyncPause.OtherDashboard) synchronized(stateLock) { _prompts.value = emptyList() }
        if (_state.value.pause != pause) updateState { it.copy(pause = pause) }
    }

    fun currentWindow(): LongRange {
        val z = zone()
        val today = Instant.ofEpochMilli(now()).atZone(z).toLocalDate()
        return today.minusDays(PhoneCalendarWindow.PAST_DAYS.toLong()).atStartOfDay(z).toInstant().toEpochMilli()..
            today.plusDays(_preferences.value.window.days.toLong() + 1L).atStartOfDay(z).toInstant().toEpochMilli()
    }

    suspend fun sync(keepaliveMs: Long = PhoneSyncLimits.KEEPALIVE_MS, waitForLock: Boolean = true): PhoneSyncOutcome {
        if (waitForLock) syncMutex.lock() else if (!syncMutex.tryLock()) return PhoneSyncOutcome.Unfinished
        var ranAutoShortcut = false
        val outcome = try {
            val session = turnOffs
            val prefs = _preferences.value
            val dest = prefs.destination
            if (!prefs.isOn || dest == null) PhoneSyncOutcome.Off
            else {
                _isSyncing.value = true
                try {
                    if (_state.value.destination != dest) {
                        keys.clear()
                        updateState(session) { it.startedOver().copy(destination = dest) }
                    }
                    updateState(session) { it.copy(lastAttemptMillis = now(), pause = null) }
                    _lastError.value = null
                    val keyPair = ensureKey(session)
                    if (keyPair == null) {
                        PhoneSyncOutcome.Off
                    } else {
                        val (key, hostPending) = keyPair
                        val pending = upload(prefs, key, hostPending, keepaliveMs, session)
                        if (pending == null) {
                            PhoneSyncOutcome.Off
                        } else {
                            if (pending > 0 || _state.value.unreported.isNotEmpty() || _prompts.value.isNotEmpty()) {
                                ranAutoShortcut = exchange(key, session)
                                // Deliver any receipts created during exchange (autoAdd or read-only refusals) right away.
                                if (turnOffs == session && _state.value.unreported.isNotEmpty()) {
                                    ranAutoShortcut = exchange(key, session) || ranAutoShortcut
                                }
                            }
                            if (turnOffs != session) PhoneSyncOutcome.Off
                            else {
                                updateState(session) { it.copy(lastSyncMillis = now()) }
                                PhoneSyncOutcome.Synced
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DashboardHttpException) {
                    if (turnOffs != session) PhoneSyncOutcome.Off else handleHttpError(e, session)
                } catch (e: Exception) {
                    if (turnOffs != session) PhoneSyncOutcome.Off else describe(e).also { _lastError.value = it }.let(PhoneSyncOutcome::Failed)
                } finally {
                    _isSyncing.value = false
                }
            }
        } finally {
            syncMutex.unlock()
        }
        if (ranAutoShortcut) onRanWithoutAsking?.invoke()
        return outcome
    }

    suspend fun turnOff(deleteFromHost: Boolean, wipeCall: (suspend (deviceId: String) -> Unit)? = null): Boolean {
        synchronized(stateLock) {
            turnOffs += 1
            _prompts.value = emptyList()
            approvedOnCard.clear()
        }
        _autoAdded.value = null
        _changeError.value = null
        return syncMutex.withLock {
            keys.clear()
            deleteRefusedPluginOff = null
            val deviceId = _state.value.deviceId
            var deleted = false
            if (deleteFromHost) {
                try {
                    if (wipeCall != null) wipeCall(deviceId)
                    else host.call("POST", "$BASE/wipe", emptyList(), buildJsonObject { put("device_id", deviceId) })
                    deleted = true
                } catch (e: DashboardHttpException) {
                    val remedy = SealedHostClient.pluginOffRemedy(e.detail)
                    if (e.status == 404 && remedy == null) deleted = true
                    else { _lastError.value = describe(e); deleteRefusedPluginOff = remedy }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _lastError.value = describe(e)
                }
            }
            updateState { it.startedOver() }
            deleted
        }
    }

    suspend fun approveFromCard(changeId: String, kind: PhoneChange.Kind, sharing: Int) {
        val existing: PhoneChangePrompt? = synchronized(stateLock) {
            if (kind !in PULSE_CARD_KINDS || sharing != turnOffs) return
            val currentNow = now()
            approvedOnCard.entries.removeAll { it.value.untilMillis <= currentNow }
            val prompt = _prompts.value.firstOrNull { it.id == changeId }
            if (prompt == null) {
                approvedOnCard[changeId] = CardApproval(kind, currentNow + PhoneSyncLimits.CARD_APPROVAL_WINDOW_MS)
            }
            prompt
        }
        if (existing != null && existing.change.kind == kind) answer(existing, approve = true)
    }

    suspend fun answer(prompt: PhoneChangePrompt, approve: Boolean) = answerAll(listOf(prompt), approve)

    suspend fun answerAll(prompts: List<PhoneChangePrompt>, approve: Boolean) {
        if (prompts.isEmpty()) return
        val claimedIds = mutableSetOf<String>()
        val claimedPrompts = mutableListOf<PhoneChangePrompt>()
        val session = synchronized(stateLock) {
            val selectedIds = prompts.map { it.id }.toSet()
            _prompts.value = _prompts.value.filterNot { it.id in selectedIds }
            for (prompt in prompts) {
                if (prompt.id in _state.value.answered || !applying.add(prompt.id)) continue
                claimedIds += prompt.id
                claimedPrompts += prompt
            }
            turnOffs
        }
        if (claimedPrompts.isEmpty()) return
        try {
            for (prompt in claimedPrompts) {
                if (approve) applyNow(prompt.change, auto = false, expectedSession = session, alreadyClaimed = true)
                else recordResult(PhoneChangeResult(prompt.id, PhoneChangeResult.Outcome.DISMISSED), expectedSession = session)
            }
        } finally {
            synchronized(stateLock) { applying.removeAll(claimedIds) }
        }
    }

    suspend fun undo(added: PhoneAutoAdded) {
        dismissAutoAdded(added)
        if (!added.canUndo) return
        try {
            if (added.isAlarm) {
                if (extraChangeHandler != null) extraChangeHandler.undoAlarm(added.itemId)
                else alarmSource.cancel(added.itemId)
                return
            }
            calendarSource.removeAdded(added.itemId, added.isEvent, currentWindow())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _lastError.value = describe(e)
        }
    }

    private suspend fun ensureKey(session: Int): Pair<SealingScheme.SessionKey, Int?>? {
        val deviceId = _state.value.deviceId
        val status = host.call("GET", "$BASE/status", listOf("device_id" to deviceId), null)
        if (turnOffs != session) return null
        val generation = status.string("generation")
        val device = status["device"] as? JsonObject
        val hostKid = device?.string("kid")
        if (generation != null && _state.value.generation != null && _state.value.generation != generation) {
            updateState(session) { it.forgettingSent() }
        }
        val existing = keys.load()
        if (existing != null && existing.deviceId == deviceId && existing.kid == hostKid) {
            if (generation != null && _state.value.generation != generation) updateState(session) { it.copy(generation = generation) }
            return existing to device.int("pending")
        }
        val fresh = PhoneCrypto.scheme.newDeviceKeys()
        val answer = host.call(
            "POST", "$BASE/key", emptyList(),
            buildJsonObject {
                put("device_id", deviceId); put("device_name", deviceName().ifBlank { "Android" })
                put("public_key", NotificationE2E.base64Url(fresh.publicKey))
            },
        )
        if (turnOffs != session) return null
        val hostPublic = answer.string("host_public_key") ?: throw IOException("The host didn't return a key.")
        val kid = answer.string("kid") ?: throw IOException("The host didn't return a key.")
        val agreed = PhoneCrypto.scheme.agree(fresh, deviceId, hostPublic, kid)
        synchronized(stateLock) {
            if (turnOffs != session) return null
            keys.save(agreed)
        }
        updateState(session) { it.forgettingSent().copy(generation = answer.string("generation") ?: generation) }
        return agreed to null
    }

    private suspend fun upload(
        prefs: PhoneSyncPreferences, key: SealingScheme.SessionKey, hostPending: Int?, keepaliveMs: Long, session: Int,
    ): Int? {
        val currentNow = now()
        val z = zone()
        val cur = _state.value
        val full = cur.fingerprint != prefs.fingerprint || cur.lastFullSyncMillis == null ||
            (currentNow - cur.lastFullSyncMillis) > PhoneSyncLimits.FULL_SYNC_INTERVAL_MS
        val window = currentWindow()
        val access = calendarSource.eventAccess
        val remindersAuth = calendarSource.remindersAuthorized
        val batchMap = linkedMapOf<String, JsonElement>(
            "sent_at" to JsonPrimitive(PhoneDates.format(currentNow, z)),
            "time_zone" to JsonPrimitive(z.id),
            "sharing" to effectiveSharing(
                preferences = prefs,
                access = access,
                remindersAuthorized = remindersAuth,
                alarmsAuthorized = alarmSource.authorized,
                contactsEditable = contactsSource.access.canWrite,
            ),
        )

        val readsEvents = prefs.calendar.reads && access.reads
        val readsReminders = prefs.reminders && remindersAuth
        val hiddenShared = prefs.hiddenCalendars.map { PhoneHash.hashed("c_", it) }.toSet()
        val calendarsArr = JsonArray(
            withContext(Dispatchers.IO) { calendarSource.calendars(readsEvents, readsReminders) }
                .filterNot { it.string("id") in hiddenShared },
        )
        val calendarsHash = PhoneHash.sha256Hex(calendarsArr)
        if (full || calendarsHash != cur.calendarsHash) batchMap["calendars"] = calendarsArr

        fun sectionJson(s: Section, range: LongRange? = null) = buildJsonObject {
            put("full", full)
            range?.let { put("from", PhoneDates.format(it.first, z)); put("to", PhoneDates.format(it.last, z)) }
            put("upsert", JsonArray(s.upsert))
            put("delete", JsonArray(s.delete.map(::JsonPrimitive)))
        }

        val newEventHashes = if (readsEvents) {
            val items = calendarSource.events(window.first, window.last, prefs.hiddenCalendars, prefs.details, prefs.details && prefs.attendeeEmails, PhoneSyncLimits.MAX_EVENTS)
            diff(items, cur.eventHashes, full, items.size >= PhoneSyncLimits.MAX_EVENTS).also { s ->
                if (full || s.upsert.isNotEmpty() || s.delete.isNotEmpty()) batchMap["events"] = sectionJson(s, window)
            }.hashes
        } else emptyMap()

        val newReminderHashes = if (readsReminders) {
            val since = currentNow - PhoneSyncLimits.COMPLETED_REMINDER_DAYS.toLong() * 86_400_000L
            val items = calendarSource.reminders(prefs.hiddenCalendars, prefs.details, since, PhoneSyncLimits.MAX_REMINDERS)
            diff(items, cur.reminderHashes, full, items.size >= PhoneSyncLimits.MAX_REMINDERS).also { s ->
                if (full || s.upsert.isNotEmpty() || s.delete.isNotEmpty()) batchMap["reminders"] = sectionJson(s)
            }.hashes
        } else emptyMap()

        var newStatusHash = cur.statusHash
        var statusSent = false
        if (prefs.status) {
            val rawStatus = statusSource.snapshot(currentNow)
            if (rawStatus != null) {
                val hash = PhoneHash.sha256Hex(comparableStatus(rawStatus))
                val stale = cur.statusSentAtMillis == null || (currentNow - cur.statusSentAtMillis) > PhoneSyncLimits.STATUS_REFRESH_MS
                if (full || statusAsked || hash != cur.statusHash || stale) {
                    batchMap["status"] = JsonObject(rawStatus + ("at" to JsonPrimitive(PhoneDates.format(currentNow, z))))
                    newStatusHash = hash
                    statusSent = true
                }
            }
        } else newStatusHash = null

        var newFocusHash = cur.focusHash
        if (prefs.focus) {
            val focusJson = focusProvider()?.toWireJson(z)
            if (focusJson != null) {
                val hash = PhoneHash.sha256Hex(JsonObject(focusJson.filterKeys { it != "at" }))
                if (full || hash != cur.focusHash) {
                    batchMap["focus"] = focusJson
                    newFocusHash = hash
                }
            }
        } else newFocusHash = null

        suspend fun putOptionalSection(keyName: String, enabled: Boolean, prev: String?, build: suspend () -> JsonElement?): String? {
            if (!enabled) return null
            val el = build() ?: return prev
            val hash = PhoneHash.sha256Hex(el)
            if (full || hash != prev) batchMap[keyName] = el
            return hash
        }
        val newAlarmsHash = putOptionalSection("alarms", prefs.alarms && alarmSource.authorized, cur.alarmsHash) {
            alarmSource.alarms(currentNow, z)?.let(::JsonArray)
        }
        val newContactsHash = putOptionalSection("contacts", prefs.contacts, cur.contactsHash) {
            refreshPeople()
            JsonArray(_people.value.map(PhonePerson::toWireJson))
        }
        val newShortcutsHash = putOptionalSection("shortcuts", prefs.shortcuts, cur.shortcutsHash) {
            JsonArray(prefs.shortcutList.map(PhoneShortcut::toWireJson))
        }

        if (turnOffs != session) return null
        val batch = JsonObject(batchMap)
        val frame = PhoneHash.sha256Hex(frameOf(batch))
        val keepaliveDue = cur.lastIngestMillis == null || (currentNow - cur.lastIngestMillis) >= keepaliveMs
        val send = carriesNews(batch) || frame != cur.frameHash || hostPending == null || keepaliveDue
        var pending = hostPending ?: 0
        if (send) {
            val chunks = parts(batch, PhoneSyncLimits.BATCH_ITEMS, PhoneSyncLimits.BATCH_BYTES)
            if (frame != cur.frameHash && cur.frameHash != null) updateState(session) { it.copy(frameHash = null) }
            for (chunk in chunks) {
                if (turnOffs != session) return null
                val batchId = LocationIds.hex(16)
                val plain = PhoneHash.canonicalJson(JsonObject(chunk + ("batch_id" to JsonPrimitive(batchId)))).toByteArray()
                val env = PhoneCrypto.scheme.envelope(plain, key, batchId, _state.value.deviceId)
                pending = host.call("POST", "$BASE/ingest", emptyList(), env).int("pending") ?: 0
            }
        }
        if (turnOffs != session) return null
        updateState(session) {
            it.copy(
                eventHashes = newEventHashes, reminderHashes = newReminderHashes, calendarsHash = calendarsHash,
                statusHash = newStatusHash, statusSentAtMillis = if (statusSent) currentNow else it.statusSentAtMillis,
                focusHash = newFocusHash, alarmsHash = newAlarmsHash, contactsHash = newContactsHash, shortcutsHash = newShortcutsHash,
                fingerprint = prefs.fingerprint,
                frameHash = if (send) frame else it.frameHash,
                lastIngestMillis = if (send) currentNow else it.lastIngestMillis,
                lastFullSyncMillis = if (full) currentNow else it.lastFullSyncMillis,
            )
        }
        if (statusSent) statusAsked = false
        return pending
    }

    private suspend fun exchange(key: SealingScheme.SessionKey, session: Int): Boolean {
        if (turnOffs != session) return false
        val callId = LocationIds.hex(16)
        val reporting = _state.value.unreported
        val payload = buildJsonObject { put("call_id", callId); put("results", PhoneChangeResult.toWireJsonArray(reporting)) }
        val body = PhoneCrypto.exchangeEnvelope(PhoneHash.canonicalJson(payload).toByteArray(), "changes", key, _state.value.deviceId, callId)
        val answer = host.call("POST", "$BASE/exchange", emptyList(), body)
        if (turnOffs != session) return false
        val opened = PhoneCrypto.openExchangeAnswer(answer, "changes", key, _state.value.deviceId, callId)
            ?: throw SealingScheme.Failure("malformed exchange answer")
        val json = Json.parseToJsonElement(opened.toString(Charsets.UTF_8)) as? JsonObject
            ?: throw SealingScheme.Failure("malformed exchange answer")
        if (json.string("call_id") != callId) throw SealingScheme.Failure("exchange call_id mismatch")

        val reportedSet = reporting.toSet()
        val changes = (json["changes"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(PhoneChange::fromJson) }
        val waitingIds = changes.map { it.id }.toSet()
        updateState(session) { cur ->
            val rem = cur.unreported.filterNot { it in reportedSet }
            val remSet = rem.toSet()
            cur.copy(unreported = rem, answered = cur.answered.filter { (id, res) -> id in waitingIds || res in remSet })
        }

        val prefs = _preferences.value
        var ranAutoShortcut = false
        val fresh = mutableListOf<PhoneChangePrompt>()
        for (change in changes) {
            if (turnOffs != session) return false
            val isApplying = synchronized(stateLock) { change.id in applying }
            if (isApplying) continue
            _state.value.answered[change.id]?.let { known -> queueUnreported(known, session); continue }
            if (!prefs.allows(change.kind)) { queueUnreported(refusal(change), session); continue }
            if (extraChangeHandler == null && change.kind == PhoneChange.Kind.RUN_SHORTCUT &&
                change.fields.shortcut?.let(prefs::listedShortcut) == null
            ) {
                recordResult(
                    PhoneChangeResult(change.id, PhoneChangeResult.Outcome.FAILED, note = "The user doesn't let Hermes run a shortcut by that name any more"),
                    expectedSession = session,
                )
                continue
            }
            val approved = synchronized(stateLock) { approvedOnCard.remove(change.id) }
            when {
                approved != null && approved.untilMillis > now() && approved.kind == change.kind ->
                    applyNow(change, auto = false, expectedSession = session)
                change.auto && change.kind.addsWithoutAsking && prefs.autoAdd &&
                    (change.kind != PhoneChange.Kind.SET_TIMER || alarmSource.canLaunchSystemTimer) ->
                    applyNow(change, auto = true, expectedSession = session)
                extraChangeHandler == null && change.kind == PhoneChange.Kind.RUN_SHORTCUT &&
                    change.auto && prefs.effectiveShortcutsAuto && shortcutRunner.canRun -> {
                    val scope = asyncScope
                    if (scope != null) {
                        val claimed = synchronized(stateLock) { applying.add(change.id) }
                        if (claimed) {
                            scope.launch {
                                applyNow(change, auto = true, expectedSession = session, alreadyClaimed = true)
                                onRanWithoutAsking?.invoke()
                            }
                        }
                    } else {
                        applyNow(change, auto = true, expectedSession = session)
                        ranAutoShortcut = true
                    }
                }
                else -> fresh += PhoneChangePrompt(
                    change = change, calendarTitle = calendarTitleFor(change),
                    alarmTitle = alarmTitleFor(change), personName = personNameFor(change),
                )
            }
        }
        val currentNow = now()
        synchronized(stateLock) {
            if (session == turnOffs) {
                _prompts.value = fresh.filter { p ->
                    p.id !in applying && p.id !in _state.value.answered &&
                        (approvedOnCard[p.id]?.let { it.kind != p.change.kind || it.untilMillis <= currentNow } ?: true)
                }
            }
        }
        return ranAutoShortcut
    }

    private suspend fun applyNow(
        change: PhoneChange,
        auto: Boolean,
        expectedSession: Int = turnOffs,
        alreadyClaimed: Boolean = false,
    ) {
        if (!alreadyClaimed) currentCoroutineContext().ensureActive()
        val claimed = if (alreadyClaimed) true else synchronized(stateLock) {
            if (expectedSession != turnOffs || _state.value.answered.containsKey(change.id)) false
            else applying.add(change.id)
        }
        if (!claimed) return
        // Once claimed, keep the native mutation and receipt recording atomic across caller cancellation
        // (e.g. closing the assistant overlay mid-poll) so a committed write is never re-applied.
        withContext(NonCancellable) {
            try {
                if (!_preferences.value.allows(change.kind)) { recordResult(refusal(change), expectedSession); return@withContext }
                if (!change.kind.isEvent && !change.kind.isReminder) {
                    if (extraChangeHandler != null) {
                        recordResult(extraChangeHandler.apply(change) ?: refusal(change), expectedSession)
                    } else when {
                        change.kind.isAlarm -> applyAlarm(change, auto, expectedSession)
                        change.kind == PhoneChange.Kind.RUN_SHORTCUT -> applyShortcut(change, expectedSession)
                        change.kind.isContact -> applyContact(change, expectedSession)
                        else -> recordResult(refusal(change), expectedSession)
                    }
                    return@withContext
                }
                try {
                    val itemId = calendarSource.apply(change, currentWindow())
                    recordResult(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.APPLIED, itemId), expectedSession)
                    if (change.kind.isAddition && itemId != null && expectedSession == turnOffs) {
                        updateState { cur ->
                            if (change.kind.isEvent) cur.copy(eventHashes = mapOf(itemId to "") + cur.eventHashes)
                            else cur.copy(reminderHashes = mapOf(itemId to "") + cur.reminderHashes)
                        }
                    }
                    if (auto && itemId != null && expectedSession == turnOffs) {
                        _autoAdded.value = PhoneAutoAdded(change.id, itemId, change.fields.title.orEmpty(), calendarTitleFor(change), change.kind.isEvent)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    recordFailure(change.id, e, expectedSession, showUser = !auto)
                }
            } finally {
                synchronized(stateLock) { applying.remove(change.id) }
            }
        }
        currentCoroutineContext().ensureActive()
    }

    private suspend fun applyAlarm(change: PhoneChange, auto: Boolean, expectedSession: Int) {
        try {
            val applied = alarmSource.apply(change, now())
            recordResult(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.APPLIED, applied.itemId, applied.note), expectedSession)
            if (auto && (change.kind == PhoneChange.Kind.SET_ALARM || change.kind == PhoneChange.Kind.SET_TIMER) && expectedSession == turnOffs) {
                val isTimer = change.kind == PhoneChange.Kind.SET_TIMER
                val label = change.fields.label ?: if (isTimer) "Timer" else "Alarm"
                _autoAdded.value = PhoneAutoAdded(change.id, applied.itemId.orEmpty(), label, isEvent = false, isAlarm = !isTimer, isTimer = isTimer)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: PhoneAlarmError.NotOnScreen) {
            // Auto-triggered system timer while backgrounded stays unanswered until Conduit is on screen.
            if (!auto) recordFailure(change.id, e, expectedSession)
        } catch (e: Exception) {
            recordFailure(change.id, e, expectedSession, showUser = !auto || change.kind == PhoneChange.Kind.SET_TIMER)
        }
    }

    private suspend fun applyShortcut(change: PhoneChange, expectedSession: Int) {
        val shortcut = change.fields.shortcut?.let(_preferences.value::listedShortcut)
        if (shortcut == null) {
            recordResult(
                PhoneChangeResult(change.id, PhoneChangeResult.Outcome.FAILED, note = "The user doesn't let Hermes run a shortcut by that name any more"),
                expectedSession,
            )
            return
        }
        val asker = synchronized(stateLock) { ShortcutAsker(_state.value.deviceId, turnOffs, _preferences.value.destination) }
        fun sameAsker(): Boolean = synchronized(stateLock) {
            _state.value.deviceId == asker.deviceId && turnOffs == asker.turnOffs &&
                _preferences.value.destination == asker.destination && _preferences.value.shortcuts
        }
        try {
            val output = shortcutRunner.run(shortcut, change.fields.input)
            if (!sameAsker()) return
            recordResult(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.APPLIED, result = output), expectedSession)
        } catch (e: CancellationException) {
            throw e
        } catch (_: PhoneShortcutError.Cancelled) {
            if (sameAsker()) recordResult(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.DISMISSED), expectedSession)
        } catch (_: PhoneShortcutError.NotOnScreen) {
            // Leave unanswered so the card returns on the next exchange when Conduit is open.
        } catch (e: Exception) {
            if (!sameAsker()) return
            recordFailure(change.id, e, expectedSession)
        }
    }

    private suspend fun applyContact(change: PhoneChange, expectedSession: Int) {
        try {
            val target = change.contactId?.let { id -> _people.value.firstOrNull { it.id == id } }
            val existingId = if (change.kind == PhoneChange.Kind.ADD_CONTACT) null else {
                target?.contactId ?: change.contactId?.let { id -> contactsSource.identifiers(setOf(id))?.get(id) }
                    ?: throw PhoneContactChangeError.NotFound()
            }
            val nativeId = contactsSource.applyChange(change, existingId)
            val sharedId = PhonePerson.idForContact(nativeId)
            when (change.kind) {
                PhoneChange.Kind.DELETE_CONTACT -> {
                    val removeId = change.contactId ?: sharedId
                    savePeople(_people.value.filterNot { it.id == removeId || it.contactId == nativeId })
                }
                PhoneChange.Kind.ADD_CONTACT, PhoneChange.Kind.UPDATE_CONTACT -> {
                    val updated = (contactsSource.read(listOf(nativeId))[nativeId] as? PhoneContactRead.Person)?.person
                    if (updated != null) {
                        val rel = change.fields.contact?.relation ?: target?.relation
                        val merged = updated.copy(relation = rel)
                        val cur = _people.value
                        val idx = cur.indexOfFirst { it.id == merged.id }
                        savePeople(if (idx >= 0) cur.toMutableList().apply { set(idx, merged) } else cur + merged)
                    } else if (target != null && change.fields.contact?.relation != null) {
                        savePeople(_people.value.map { if (it.id == target.id) it.copy(relation = change.fields.contact.relation) else it })
                    }
                }
                else -> Unit
            }
            recordResult(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.APPLIED, itemId = sharedId), expectedSession)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recordFailure(change.id, e, expectedSession)
        }
    }

    private fun recordFailure(changeId: String, error: Throwable, expectedSession: Int, showUser: Boolean = true) {
        val msg = describe(error)
        recordResult(PhoneChangeResult(changeId, PhoneChangeResult.Outcome.FAILED, note = msg), expectedSession)
        if (showUser) {
            _lastError.value = msg
            _changeError.value = PhoneChangeFailure(changeId, msg)
        }
    }

    private fun alarmTitleFor(change: PhoneChange): String? =
        extraChangeHandler?.alarmTitle(change) ?: change.alarmId?.let(alarmSource::title)

    private fun personNameFor(change: PhoneChange): String? =
        extraChangeHandler?.personName(change) ?: change.contactId?.let { id -> _people.value.firstOrNull { it.id == id }?.name }

    private fun refusal(change: PhoneChange) =
        PhoneChangeResult(change.id, PhoneChangeResult.Outcome.FAILED, note = refusalNote(change.kind))

    private fun queueUnreported(result: PhoneChangeResult, expectedSession: Int? = null) = updateState(expectedSession) { cur ->
        if (result in cur.unreported) cur else cur.copy(unreported = cur.unreported + result)
    }

    private suspend fun calendarTitleFor(change: PhoneChange): String? =
        if (change.kind.isEvent || change.kind.isReminder) {
            withContext(Dispatchers.IO) {
                calendarSource.calendarTitle(change.fields.calendarId ?: change.fields.listId, change.kind.isEvent)
            }
        } else null

    private fun recordResult(result: PhoneChangeResult, expectedSession: Int = turnOffs) {
        updateState(expectedSession) { it.copy(answered = it.answered + (result.id to result), unreported = it.unreported + result) }
    }

    private fun handleHttpError(e: DashboardHttpException, session: Int): PhoneSyncOutcome {
        fun pause(p: PhoneSyncPause) = PhoneSyncOutcome.Paused(p).also { updateState(session) { it.copy(pause = p) } }
        return when {
            e.status == 401 || e.status == 403 -> pause(PhoneSyncPause.SignInRequired)
            e.status == 404 -> pause(SealedHostClient.pluginOffRemedy(e.detail)?.let(PhoneSyncPause::PluginOff) ?: PhoneSyncPause.PluginMissing)
            e.status == 409 && HostKeyConflict.isKeyLoss(e.detail) -> {
                keys.clear(); updateState(session) { it.forgettingSent() }; _lastError.value = e.detail; PhoneSyncOutcome.Unfinished
            }
            e.status == 409 && HostKeyConflict.isNewerPluginStore(e.detail) -> pause(PhoneSyncPause.PluginMissing)
            e.status == 400 || e.status == 409 || e.status == 413 -> pause(PhoneSyncPause.Refused(e.detail))
            else -> describe(e).also { _lastError.value = it }.let(PhoneSyncOutcome::Failed)
        }
    }

    private fun updateState(expectedSession: Int? = null, edit: (PhoneSyncState) -> PhoneSyncState) = synchronized(stateLock) {
        if (expectedSession != null && expectedSession != turnOffs) return@synchronized
        val next = edit(_state.value)
        if (next != _state.value) { _state.value = next; onState(next) }
    }

    companion object {
        const val BASE = "/api/plugins/conduit_push/phone"
        val FRAME_KEYS = setOf("sent_at", "time_zone", "sharing", "batch_id")
        val PULSE_CARD_KINDS: Set<PhoneChange.Kind> = setOf(
            PhoneChange.Kind.ADD_EVENT, PhoneChange.Kind.ADD_REMINDER,
            PhoneChange.Kind.DELETE_EVENT, PhoneChange.Kind.DELETE_REMINDER,
        )

        fun frameOf(batch: JsonObject): JsonObject = JsonObject(batch.filterKeys { it == "time_zone" || it == "sharing" })
        fun carriesNews(batch: JsonObject): Boolean = batch.keys.any { it !in FRAME_KEYS }

        /** Normalizes a status snapshot for change detection (drops `at`, buckets battery >20% to 5%). */
        fun comparableStatus(status: JsonObject): JsonObject {
            val out = status.filterKeys { it != "at" }.toMutableMap()
            val battery = (status["battery"] as? JsonPrimitive)?.doubleOrNull
            if (battery != null && battery > 0.20) {
                out["battery"] = JsonPrimitive(floor(battery * 20.0) / 20.0)
            }
            return JsonObject(out)
        }

        /** Narrows [preferences]'s `sharing` JSON against live OS permissions. */
        fun effectiveSharing(
            preferences: PhoneSyncPreferences, access: PhoneCalendarAccess, remindersAuthorized: Boolean,
            alarmsAuthorized: Boolean = false, photosAuthorized: Boolean = false, contactsEditable: Boolean = true,
        ): JsonObject {
            val cal = when (preferences.calendar to access) {
                PhoneCalendarAccess.FULL to PhoneCalendarAccess.FULL -> PhoneCalendarAccess.FULL
                PhoneCalendarAccess.READ_ONLY to PhoneCalendarAccess.FULL,
                PhoneCalendarAccess.READ_ONLY to PhoneCalendarAccess.READ_ONLY,
                PhoneCalendarAccess.FULL to PhoneCalendarAccess.READ_ONLY -> PhoneCalendarAccess.READ_ONLY
                PhoneCalendarAccess.FULL to PhoneCalendarAccess.WRITE_ONLY,
                PhoneCalendarAccess.WRITE_ONLY to PhoneCalendarAccess.FULL,
                PhoneCalendarAccess.WRITE_ONLY to PhoneCalendarAccess.WRITE_ONLY -> PhoneCalendarAccess.WRITE_ONLY
                else -> PhoneCalendarAccess.OFF
            }
            val rem = preferences.reminders && remindersAuthorized
            return preferences.copy(
                calendar = cal, reminders = rem,
                details = preferences.details && (cal.reads || rem),
                attendeeEmails = preferences.attendeeEmails && cal.reads,
                alarms = preferences.alarms && alarmsAuthorized,
                contactsEdit = preferences.contactsEdit && contactsEditable,
                photos = preferences.photos && photosAuthorized,
            ).sharingJson()
        }

        fun diff(items: List<JsonObject>, sent: Map<String, String>, full: Boolean, truncated: Boolean = false): Section {
            val hashes = LinkedHashMap<String, String>(items.size)
            val upsert = mutableListOf<JsonObject>()
            for (item in items) {
                val id = item.string("id") ?: continue
                val h = PhoneHash.sha256Hex(item)
                hashes[id] = h
                if (full || sent[id] != h) upsert += item
            }
            val delete = if (full || truncated) emptyList() else sent.keys.filter { it !in hashes }.sorted()
            return Section(upsert, delete, hashes)
        }

        /** Splits a large upload into chunks bounded by [maxItems] and ~[maxBytes], deletions first. */
        fun parts(batch: JsonObject, maxItems: Int = PhoneSyncLimits.BATCH_ITEMS, maxBytes: Int = PhoneSyncLimits.BATCH_BYTES): List<JsonObject> {
            fun jsonSize(el: JsonElement) = PhoneHash.canonicalJson(el).toByteArray().size
            val headMap = batch.toMutableMap()
            val laterMap = batch.filterKeys { it in FRAME_KEYS }.toMutableMap()
            val deletes = mutableListOf<Triple<String, String, JsonElement>>()
            val upserts = mutableListOf<Triple<String, String, JsonElement>>()
            for (sec in listOf("events", "reminders", "photos")) {
                val body = batch[sec] as? JsonObject ?: continue
                (body["delete"] as? JsonArray).orEmpty().mapTo(deletes) { Triple(sec, "delete", it) }
                (body["upsert"] as? JsonArray).orEmpty().mapTo(upserts) { Triple(sec, "upsert", it) }
                headMap[sec] = JsonObject(body + ("upsert" to JsonArray(emptyList())) +
                    if ("delete" in body) mapOf("delete" to JsonArray(emptyList())) else emptyMap())
                laterMap[sec] = JsonObject(
                    buildMap {
                        put("full", JsonPrimitive(false)); put("upsert", JsonArray(emptyList())); put("delete", JsonArray(emptyList()))
                        body["from"]?.let { put("from", it) }; body["to"]?.let { put("to", it) }
                    },
                )
            }
            val headObj = JsonObject(headMap); val laterObj = JsonObject(laterMap)
            var items = listOf("calendars", "alarms", "contacts", "shortcuts").sumOf { (headMap[it] as? JsonArray)?.size ?: 0 }
            var bytes = jsonSize(headObj); var base = headObj
            val taken = linkedMapOf<String, MutableMap<String, MutableList<JsonElement>>>()
            val out = mutableListOf<JsonObject>()
            fun closePart() {
                val part = base.toMutableMap()
                for ((sec, lists) in taken) {
                    part[sec] = JsonObject((part[sec] as? JsonObject).orEmpty() + lists.mapValues { JsonArray(it.value.toList()) })
                }
                out += JsonObject(if (out.isNotEmpty()) part.filterKeys { it in FRAME_KEYS || it in taken } else part)
            }
            for ((sec, list, item) in deletes + upserts) {
                val itemBytes = jsonSize(item) + 1
                if (!(out.isNotEmpty() && taken.isEmpty()) && (items + 1 > maxItems || bytes + itemBytes > maxBytes)) {
                    closePart(); base = laterObj; taken.clear(); items = 0; bytes = jsonSize(laterObj)
                }
                taken.getOrPut(sec) { linkedMapOf() }.getOrPut(list) { mutableListOf() }.add(item)
                items += 1; bytes += itemBytes
            }
            closePart()
            return out
        }

        fun refusalNote(kind: PhoneChange.Kind): String = when {
            kind.isAlarm -> "The user doesn't let Hermes set alarms on this phone"
            kind == PhoneChange.Kind.RUN_SHORTCUT -> "The user doesn't let Hermes run shortcuts on this phone"
            kind.isContact -> "The user doesn't let Hermes change their contacts"
            kind == PhoneChange.Kind.SEND_PHOTO -> "The user doesn't share their photos with Hermes on this phone"
            kind.isEvent -> "The user doesn't let Hermes make this change to their calendar (read-only or not shared)"
            else -> "The user doesn't let Hermes change their reminders (read-only or not shared)"
        }

        fun describe(error: Throwable): String = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
    }
}
