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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.Instant
import java.time.ZoneId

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
) {
    data class Section(val upsert: List<JsonObject>, val delete: List<String>, val hashes: Map<String, String>)
    private data class CardApproval(val kind: PhoneChange.Kind, val untilMillis: Long)

    private val syncMutex = Mutex()
    private val stateLock = Any()
    private val applying = mutableSetOf<String>()
    private val approvedOnCard = mutableMapOf<String, CardApproval>()

    private val _preferences = MutableStateFlow(initialPreferences)
    val preferences: StateFlow<PhoneSyncPreferences> = _preferences.asStateFlow()
    private val _state = MutableStateFlow(initialState)
    val state: StateFlow<PhoneSyncState> = _state.asStateFlow()
    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()
    private val _prompts = MutableStateFlow<List<PhoneChangePrompt>>(emptyList())
    val prompts: StateFlow<List<PhoneChangePrompt>> = _prompts.asStateFlow()
    private val _autoAdded = MutableStateFlow<PhoneAutoAdded?>(null)
    val autoAdded: StateFlow<PhoneAutoAdded?> = _autoAdded.asStateFlow()

    var deleteRefusedPluginOff: String? = null
        private set

    @Volatile
    private var turnOffs = 0
    val sharingSession: Int get() = turnOffs

    fun savePreferences(prefs: PhoneSyncPreferences) { _preferences.value = prefs; onPreferences(prefs) }
    fun dismissAutoAdded(added: PhoneAutoAdded? = null) { if (added == null || _autoAdded.value == added) _autoAdded.value = null }

    /** Clears transient in-memory prompts/banners on sign-out without wiping stored dashboard binding. */
    fun clearActivePrompts() {
        synchronized(stateLock) {
            _prompts.value = emptyList()
            approvedOnCard.clear()
        }
        _autoAdded.value = null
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

    suspend fun sync(keepaliveMs: Long = PhoneSyncLimits.KEEPALIVE_MS): PhoneSyncOutcome = syncMutex.withLock {
        val session = turnOffs
        val prefs = _preferences.value
        val dest = prefs.destination
        if (!prefs.isOn || dest == null) return PhoneSyncOutcome.Off
        _isSyncing.value = true
        try {
            if (_state.value.destination != dest) {
                keys.clear()
                updateState(session) { it.startedOver().copy(destination = dest) }
            }
            updateState(session) { it.copy(lastAttemptMillis = now(), pause = null) }
            _lastError.value = null
            val (key, hostPending) = ensureKey(session) ?: return PhoneSyncOutcome.Off
            val pending = upload(prefs, key, hostPending, keepaliveMs, session) ?: return PhoneSyncOutcome.Off
            if (pending > 0 || _state.value.unreported.isNotEmpty() || _prompts.value.isNotEmpty()) {
                exchange(key, session)
                // Deliver any receipts created during exchange (autoAdd or read-only refusals) right away.
                if (turnOffs == session && _state.value.unreported.isNotEmpty()) exchange(key, session)
            }
            if (turnOffs != session) return PhoneSyncOutcome.Off
            updateState(session) { it.copy(lastSyncMillis = now()) }
            PhoneSyncOutcome.Synced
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

    suspend fun turnOff(deleteFromHost: Boolean): Boolean = syncMutex.withLock {
        synchronized(stateLock) {
            turnOffs += 1
            _prompts.value = emptyList()
            approvedOnCard.clear()
        }
        _autoAdded.value = null
        keys.clear()
        deleteRefusedPluginOff = null
        val deviceId = _state.value.deviceId
        var deleted = false
        if (deleteFromHost) {
            try {
                host.call("POST", "$BASE/wipe", emptyList(), buildJsonObject { put("device_id", deviceId) })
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

    suspend fun answer(prompt: PhoneChangePrompt, approve: Boolean) {
        val session = synchronized(stateLock) {
            _prompts.value = _prompts.value.filterNot { it.id == prompt.id }
            turnOffs
        }
        if (approve) applyNow(prompt.change, auto = false, expectedSession = session)
        else recordResult(PhoneChangeResult(prompt.id, PhoneChangeResult.Outcome.DISMISSED), expectedSession = session)
    }

    suspend fun undo(added: PhoneAutoAdded) {
        dismissAutoAdded(added)
        try {
            if (added.isAlarm) { extraChangeHandler?.undoAlarm(added.itemId); return }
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
            "sharing" to effectiveSharing(prefs, access, remindersAuth),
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
                fingerprint = prefs.fingerprint,
                frameHash = if (send) frame else it.frameHash,
                lastIngestMillis = if (send) currentNow else it.lastIngestMillis,
                lastFullSyncMillis = if (full) currentNow else it.lastFullSyncMillis,
            )
        }
        return pending
    }

    private suspend fun exchange(key: SealingScheme.SessionKey, session: Int) {
        if (turnOffs != session) return
        val callId = LocationIds.hex(16)
        val reporting = _state.value.unreported
        val payload = buildJsonObject { put("call_id", callId); put("results", PhoneChangeResult.toWireJsonArray(reporting)) }
        val body = PhoneCrypto.exchangeEnvelope(PhoneHash.canonicalJson(payload).toByteArray(), "changes", key, _state.value.deviceId, callId)
        val answer = host.call("POST", "$BASE/exchange", emptyList(), body)
        if (turnOffs != session) return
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
        val fresh = mutableListOf<PhoneChangePrompt>()
        for (change in changes) {
            if (turnOffs != session) return
            val isApplying = synchronized(stateLock) { change.id in applying }
            if (isApplying) continue
            _state.value.answered[change.id]?.let { known -> queueUnreported(known, session); continue }
            if (!prefs.allows(change.kind)) { queueUnreported(refusal(change), session); continue }
            val approved = synchronized(stateLock) { approvedOnCard.remove(change.id) }
            when {
                approved != null && approved.untilMillis > now() && approved.kind == change.kind ->
                    applyNow(change, auto = false, expectedSession = session)
                change.auto && change.kind.addsWithoutAsking && prefs.autoAdd ->
                    applyNow(change, auto = true, expectedSession = session)
                else -> fresh += PhoneChangePrompt(
                    change = change, calendarTitle = calendarTitleFor(change),
                    alarmTitle = extraChangeHandler?.alarmTitle(change), personName = extraChangeHandler?.personName(change),
                )
            }
        }
        val currentNow = now()
        synchronized(stateLock) {
            if (session == turnOffs) {
                _prompts.value = fresh.filter { p ->
                    approvedOnCard[p.id]?.let { it.kind != p.change.kind || it.untilMillis <= currentNow } ?: true
                }
            }
        }
    }

    private suspend fun applyNow(change: PhoneChange, auto: Boolean, expectedSession: Int = turnOffs) {
        val claimed = synchronized(stateLock) {
            if (expectedSession != turnOffs || _state.value.answered.containsKey(change.id)) false
            else applying.add(change.id)
        }
        if (!claimed) return
        try {
            if (!_preferences.value.allows(change.kind)) { recordResult(refusal(change), expectedSession); return }
            if (!change.kind.isEvent && !change.kind.isReminder) {
                recordResult(extraChangeHandler?.apply(change) ?: refusal(change), expectedSession)
                return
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
                val msg = describe(e)
                recordResult(PhoneChangeResult(change.id, PhoneChangeResult.Outcome.FAILED, note = msg), expectedSession)
                if (!auto) _lastError.value = msg
            }
        } finally {
            synchronized(stateLock) { applying.remove(change.id) }
        }
    }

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

        /** Narrows [preferences]'s `sharing` JSON against live OS permissions. */
        fun effectiveSharing(
            preferences: PhoneSyncPreferences, access: PhoneCalendarAccess, remindersAuthorized: Boolean,
            alarmsAuthorized: Boolean = false, photosAuthorized: Boolean = false,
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
