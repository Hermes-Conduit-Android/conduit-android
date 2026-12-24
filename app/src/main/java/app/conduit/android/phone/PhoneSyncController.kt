package app.conduit.android.phone

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import app.conduit.android.location.HostCall
import app.conduit.android.location.LocationBinding
import app.conduit.android.location.SealedHostClient
import app.conduit.android.location.SharingStorage
import app.conduit.android.location.StoredSealedKey
import app.conduit.android.net.BoundDestinationChangedException
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.push.DashboardRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

enum class PhoneSyncReason {
    CONNECTED, FOREGROUND, MESSAGE_SENT, TURN_FINISHED, CALENDAR_CHANGED, FOCUS_CHANGED, PUSH, ANSWERED, MANUAL, TURNED_ON, ASSISTANT_CHECK,
}

data class PhoneCalendarRow(val id: String, val title: String, val nativeId: String?, val isReminder: Boolean)

data class PhoneSyncUiState(
    val preferences: PhoneSyncPreferences = PhoneSyncPreferences(),
    val syncState: PhoneSyncState = PhoneSyncState(),
    val destination: LocationBinding? = null,
    val isSyncing: Boolean = false,
    val lastError: String? = null,
    val deletePending: Boolean = false,
    val calendars: List<PhoneCalendarRow> = emptyList(),
    val reminders: List<LocalRemindersPhoneSource.StoredReminder> = emptyList(),
    val people: List<PhonePerson> = emptyList(),
    val peopleProblems: Map<String, PhonePersonProblem> = emptyMap(),
    val contactsAccess: PhoneContactsAccess = PhoneContactsAccess.DENIED,
    val alarms: List<PhoneAlarmRecord> = emptyList(),
    val focus: PhoneFocusSnapshot? = null,
    val manualFocus: PhoneFocusSnapshot? = null,
    val systemDndActive: Boolean = false,
    val canScheduleExactAlarms: Boolean = true,
    val photosAccess: PhonePhotoAccess = PhonePhotoAccess.DENIED,
    val photosProgress: PhonePhotoProgress = PhonePhotoProgress(),
)

/** Decoupled hooks for `IncomingCalls` and `ContactCard`. */
object PhoneSyncHooks {
    @Volatile var shouldHoldIncomingCalls: (() -> Boolean)? = null
    @Volatile var pickedPeopleState: (() -> StateFlow<PhoneSyncUiState>)? = null
}

/** App-scoped coordinator for Calendar, Reminders, and phone-services sealed sync (`ConduitApp.phoneSyncController`). */
class PhoneSyncController(
    private val context: Context,
    private val scope: CoroutineScope,
    /** Requests to one dashboard; null unless that one is signed in now. */
    private val bindHost: (dashboardId: String) -> DashboardRequest?,
    private val destination: () -> LocationBinding?,
    private val deviceName: String,
    private val now: () -> Long = System::currentTimeMillis,
    private val isLocked: () -> Boolean = { false },
    private val isForeground: () -> Boolean = { false },
) {
    private val storage = SharingStorage(context)

    val remindersSource = LocalRemindersPhoneSource(
        loadRaw = { storage.get(KEY_REMINDERS) },
        saveRaw = { runCatching { storage.putSync(KEY_REMINDERS, it) }.getOrDefault(false) },
        now = now,
        onChanged = { scheduleCalendarChangedSync() },
    )

    val calendarSource = CalendarContractPhoneSource(context, remindersSource)
    val alarmSource = AndroidPhoneAlarmSource(context, storage, isForeground = isForeground)
    val statusSource = AndroidPhoneStatusSource(context)
    val focusStore = PhoneFocusStore(context, storage, now)
    val contactsSource = AndroidContactsPhoneSource(context)
    val shortcutRunner = AndroidShortcutRunner(context = context, isForeground = isForeground)

    // Descriptions of the user's photos, and pictures waiting to go: never in a backup.
    private val photosFolder = File(context.noBackupFilesDir, "phone-photos")
    val photoSource: PhonePhotoSource = PhonePhotoLibrary(
        catalog = MediaStorePhotoCatalog(context), looker = MlKitPhotoLooker(context), places = GeocoderPhotoPlaces(context),
        file = File(photosFolder, "index.json"), now = now,
    )

    private var exactAlarmWasAuthorized = alarmSource.canScheduleExactAlarms

    private val deletionMutex = Mutex()
    private val pendingDeletionsLock = Any()
    private val debounceLock = Any()

    @Volatile
    private var pendingDeletions: List<PhoneSyncPendingDeletion> = storage.get(KEY_PENDING_DELETIONS)
        ?.let { runCatching { phoneStoreJson.decodeFromString<List<PhoneSyncPendingDeletion>>(it) }.getOrNull() }
        .orEmpty()

    @Volatile
    private var cachedCalendars: List<PhoneCalendarRow> = emptyList()

    val engine: PhoneSyncEngine = PhoneSyncEngine(
        keys = StoredSealedKey(storage, KEY_SESSION),
        host = HostCall { method, path, query, body ->
            // The host this pass is for. A pass that waited for its turn while the user switched dashboards
            // must not reach the new one: what's sealed here, photos included, was meant for the old one.
            val bound = engine.state.value.destination ?: engine.preferences.value.destination ?: throw BoundDestinationChangedException()
            requestTo(bound.dashboardId).request(method, path, bound.profile, query, body)
        },
        calendarSource = calendarSource,
        deviceName = { deviceName.ifBlank { "Android" } },
        initialPreferences = PhoneSyncPreferences.fromJson(storage.getJson(KEY_PREFS)),
        initialState = PhoneSyncState.fromJson(storage.getJson(KEY_STATE)),
        onPreferences = { prefs -> storage.putJson(KEY_PREFS, prefs.toJson()); syncUi(reloadCalendars = true) },
        onState = { st -> storage.putJson(KEY_STATE, st.toJson()); syncUi() },
        now = now,
        statusSource = statusSource,
        alarmSource = alarmSource,
        contactsSource = contactsSource,
        shortcutRunner = shortcutRunner,
        focusProvider = { focusStore.currentSnapshot() },
        initialPeople = PhonePeopleStore.load(storage),
        onPeople = { PhonePeopleStore.save(storage, it); syncUi() },
        asyncScope = scope,
        photoSource = photoSource,
        photoUploadsFolder = File(photosFolder, "uploads"),
    )

    private val dndReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action == NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED) {
                syncUi()
                if (engine.preferences.value.isOn && engine.preferences.value.focus) {
                    launchSync(PhoneSyncReason.FOCUS_CHANGED)
                }
            }
        }
    }

    val prompts: StateFlow<List<PhoneChangePrompt>> get() = engine.prompts
    val autoAdded: StateFlow<PhoneAutoAdded?> get() = engine.autoAdded
    val changeError: StateFlow<PhoneChangeFailure?> get() = engine.changeError
    val preferences: StateFlow<PhoneSyncPreferences> get() = engine.preferences
    val sharingSession: Int get() = engine.sharingSession

    private val _uiState = MutableStateFlow(snapshot())
    val uiState: StateFlow<PhoneSyncUiState> = _uiState.asStateFlow()

    private var calendarDebounceJob: Job? = null
    private var calendarReloadJob: Job? = null
    private var turnFinishedDebounceJob: Job? = null
    private var photosJob: Job? = null

    init {
        engine.onRanWithoutAsking = { runSync(PhoneSyncReason.ANSWERED) }
        val filter = IntentFilter(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) context.registerReceiver(dndReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") context.registerReceiver(dndReceiver, filter)
        }
        scope.launch { engine.isSyncing.collect { syncUi() } }
        scope.launch { engine.lastError.collect { syncUi() } }
        scope.launch { engine.people.collect { syncUi() } }
        scope.launch { engine.peopleProblems.collect { syncUi() } }
        if (engine.preferences.value.isOn && !isLocked()) {
            reloadCalendarsAsync()
            startObserving()
        }
    }

    private fun snapshot() = PhoneSyncUiState(
        preferences = engine.preferences.value,
        syncState = engine.state.value,
        destination = destination(),
        isSyncing = engine.isSyncing.value,
        lastError = engine.lastError.value,
        deletePending = pendingDeletions.isNotEmpty(),
        calendars = if (engine.preferences.value.isOn) cachedCalendars else emptyList(),
        reminders = remindersSource.all(),
        people = engine.people.value,
        peopleProblems = engine.peopleProblems.value,
        contactsAccess = contactsSource.access,
        alarms = alarmSource.activeRecords(now()),
        focus = focusStore.currentSnapshot(),
        manualFocus = focusStore.manualSnapshot(),
        systemDndActive = focusStore.isSystemDndActive(),
        canScheduleExactAlarms = alarmSource.canScheduleExactAlarms,
        photosAccess = photoSource.access,
        photosProgress = photoSource.progress,
    )

    private fun syncUi(reloadCalendars: Boolean = false) {
        if (!engine.preferences.value.isOn) cachedCalendars = emptyList()
        _uiState.value = snapshot()
        if (reloadCalendars) reloadCalendarsAsync()
    }

    fun refreshUiState() {
        val nowAuthorized = alarmSource.canScheduleExactAlarms
        if (nowAuthorized && !exactAlarmWasAuthorized) alarmSource.rescheduleAll(now())
        exactAlarmWasAuthorized = nowAuthorized
        syncUi(reloadCalendars = true)
        if (!isLocked() && engine.preferences.value.contacts) {
            scope.launch { engine.refreshPeople(); syncUi() }
        }
    }

    fun shouldHoldIncomingCalls(): Boolean =
        engine.preferences.value.isOn && engine.preferences.value.focus && focusStore.shouldHoldIncomingCalls()

    fun onShortcutCallback(uriString: String): Boolean = shortcutRunner.handleCallback(uriString)

    fun setManualFocus(active: Boolean, label: String?, holdCalls: Boolean) {
        focusStore.saveManual(active, label, holdCalls)
        syncUi()
        if (engine.preferences.value.isOn && engine.preferences.value.focus) launchSync(PhoneSyncReason.FOCUS_CHANGED)
    }

    fun cancelAlarm(id: String) {
        runCatching { alarmSource.cancel(id) }
        syncUi()
        if (engine.preferences.value.isOn && engine.preferences.value.alarms) launchSync(PhoneSyncReason.MANUAL)
    }

    fun setReminderCompleted(sharedId: String, completed: Boolean): Boolean =
        updateSavedReminder { remindersSource.setCompleted(sharedId, completed) }

    fun deleteReminder(sharedId: String): Boolean =
        updateSavedReminder { remindersSource.delete(sharedId) }

    private fun updateSavedReminder(block: () -> Unit): Boolean {
        val saved = runCatching(block).isSuccess
        if (saved) synchronized(debounceLock) { calendarDebounceJob?.cancel(); calendarDebounceJob = null }
        syncUi()
        if (saved && engine.preferences.value.isOn && engine.preferences.value.reminders) launchSync(PhoneSyncReason.MANUAL)
        return saved
    }

    fun onAlarmsChanged() {
        syncUi()
        if (engine.preferences.value.isOn && engine.preferences.value.alarms) launchSync(PhoneSyncReason.MANUAL)
    }

    fun pickContact(uri: Uri) {
        scope.launch {
            val person = contactsSource.readPickedContactUri(uri) ?: return@launch
            engine.savePeople(PhonePeopleStore.merging(listOf(person), engine.people.value))
            if (engine.preferences.value.isOn && engine.preferences.value.contacts) runSync(PhoneSyncReason.MANUAL)
        }
    }

    fun updatePersonRelation(personId: String, relation: String) {
        val clean = relation.trim().take(PhonePerson.RELATION_LENGTH).takeIf { it.isNotEmpty() }
        engine.savePeople(engine.people.value.map { if (it.id == personId) it.copy(relation = clean) else it })
        if (engine.preferences.value.isOn && engine.preferences.value.contacts) launchSync(PhoneSyncReason.MANUAL)
    }

    fun removePerson(personId: String) {
        engine.savePeople(engine.people.value.filterNot { it.id == personId })
        if (engine.preferences.value.isOn && engine.preferences.value.contacts) launchSync(PhoneSyncReason.MANUAL)
    }

    fun addOrUpdateShortcut(shortcut: PhoneShortcut) {
        val cur = engine.preferences.value
        val next = cur.copy(shortcutList = (cur.shortcutList.filterNot { it.id == shortcut.id } + shortcut).take(PhoneShortcut.MAXIMUM))
        if (cur.isOn) updatePreferences(next) else engine.savePreferences(next)
    }

    fun removeShortcut(id: String) {
        val cur = engine.preferences.value
        val next = cur.copy(shortcutList = cur.shortcutList.filterNot { it.id == id })
        if (cur.isOn) updatePreferences(next) else engine.savePreferences(next)
    }

    private fun reloadCalendarsAsync() {
        if (isLocked() || !engine.preferences.value.isOn) {
            cachedCalendars = emptyList()
            _uiState.value = snapshot()
            return
        }
        synchronized(debounceLock) {
            calendarReloadJob?.cancel()
            calendarReloadJob = scope.launch(Dispatchers.IO) {
                val rows = calendarSource.calendarRows()
                cachedCalendars = if (!isLocked() && engine.preferences.value.isOn) rows else emptyList()
                _uiState.value = snapshot()
            }
        }
    }

    fun startObserving() {
        if (!isLocked() && engine.preferences.value.isOn) calendarSource.startObservingChanges { scheduleCalendarChangedSync() }
    }

    private fun stopObservingAndCancel() {
        calendarSource.stopObservingChanges()
        synchronized(debounceLock) {
            calendarDebounceJob?.cancel()
            calendarDebounceJob = null
            calendarReloadJob?.cancel()
            calendarReloadJob = null
            turnFinishedDebounceJob?.cancel()
            turnFinishedDebounceJob = null
            photosJob?.cancel()
            photosJob = null
        }
    }

    private fun scheduleCalendarChangedSync() {
        if (isLocked() || !engine.preferences.value.isOn) return
        synchronized(debounceLock) {
            calendarDebounceJob?.cancel()
            calendarDebounceJob = scope.launch { delay(CALENDAR_CHANGE_DEBOUNCE_MS); runSync(PhoneSyncReason.CALENDAR_CHANGED) }
        }
    }

    fun turnOn(choices: PhoneSyncPreferences): Boolean {
        val dest = destination() ?: return false
        val next = choices.copy(destination = dest, otherProfiles = false)
        if (!next.sharesAnything) return false
        engine.savePreferences(next)
        startObserving()
        launchSync(PhoneSyncReason.TURNED_ON, requireOn = false, reloadCalendars = true)
        return true
    }

    fun updatePreferences(choices: PhoneSyncPreferences) {
        val dest = engine.preferences.value.destination ?: return
        val next = choices.copy(destination = dest)
        if (!next.sharesAnything) { turnOff(deleteFromHost = true); return }
        engine.savePreferences(next)
        startObserving()
        launchSync(PhoneSyncReason.MANUAL, requireOn = false, reloadCalendars = true)
    }

    fun turnOff(deleteFromHost: Boolean, onDone: (Boolean) -> Unit = {}) {
        scope.launch {
            val dest = engine.preferences.value.destination
            val deviceId = engine.state.value.deviceId
            val canReach = deleteFromHost && dest != null && destination()?.dashboardId == dest.dashboardId
            stopObservingAndCancel()
            focusStore.clear()
            engine.savePreferences(PhoneSyncPreferences())
            val deleted = engine.turnOff(
                deleteFromHost = canReach,
                wipeCall = if (canReach && dest != null) {
                    { devId ->
                        requestTo(dest.dashboardId).request("POST", "${PhoneSyncEngine.BASE}/wipe", dest.profile, emptyList(), buildJsonObject { put("device_id", devId) })
                    }
                } else null,
            )
            if (deleteFromHost && !deleted && dest != null) {
                val item = PhoneSyncPendingDeletion(dest.dashboardId, dest.profile, deviceId)
                synchronized(pendingDeletionsLock) {
                    savePendingDeletionsLocked(pendingDeletions.filterNot { it == item } + item)
                }
            }
            syncUi(reloadCalendars = true)
            onDone(deleted || !deleteFromHost)
        }
    }

    /** Stops observing and clears active prompts/banners when the user signs out. */
    fun onSignedOut() {
        stopObservingAndCancel()
        engine.clearActivePrompts()
        syncUi()
    }

    /** Clears stored phone-sync key, preferences, sync state, and pending wipes for a removed dashboard. */
    fun forgetDashboard(dashboardId: String) {
        val boundMatch = engine.preferences.value.destination?.dashboardId == dashboardId ||
            engine.state.value.destination?.dashboardId == dashboardId
        if (boundMatch) {
            stopObservingAndCancel()
            focusStore.clear()
            engine.forgetLocal()
            storage.remove(KEY_PREFS)
            storage.remove(KEY_STATE)
            storage.remove(KEY_SESSION)
            cachedCalendars = emptyList()
        }
        synchronized(pendingDeletionsLock) {
            val remaining = pendingDeletions.filterNot { it.dashboardId == dashboardId }
            if (remaining.size != pendingDeletions.size) savePendingDeletionsLocked(remaining)
        }
        syncUi()
    }

    fun answerChange(prompt: PhoneChangePrompt, approve: Boolean) = answerChanges(listOf(prompt), approve)

    fun answerChanges(prompts: List<PhoneChangePrompt>, approve: Boolean) {
        if (prompts.isEmpty()) return
        scope.launch { engine.answerAll(prompts, approve); syncUi(); runSync(PhoneSyncReason.ANSWERED) }
    }

    fun undoAutoAdded(added: PhoneAutoAdded) {
        scope.launch { engine.undo(added); runSync(PhoneSyncReason.MANUAL) }
    }

    fun dismissAutoAdded(added: PhoneAutoAdded? = null) = engine.dismissAutoAdded(added)
    fun dismissChangeError(error: PhoneChangeFailure? = null) = engine.dismissChangeError(error)

    suspend fun applyPulseApproval(changeId: String, kind: PhoneChange.Kind, sharing: Int): PhoneSyncOutcome {
        engine.approveFromCard(changeId, kind, sharing)
        val outcome = runSync(PhoneSyncReason.ANSWERED)
        return if (engine.state.value.unreported.any { it.id == changeId }) runSync(PhoneSyncReason.ANSWERED) else outcome
    }

    fun onAppOpened() {
        if (isLocked()) return
        startObserving()
        launchSync(PhoneSyncReason.FOREGROUND, requireOn = false)
    }

    fun onConnected() { if (!isLocked()) launchSync(PhoneSyncReason.CONNECTED, requireOn = false) }

    fun onDashboardChanged() {
        if (isLocked()) return
        syncUi()
        launchSync(PhoneSyncReason.CONNECTED, requireOn = false)
    }

    fun onMessageSent() { if (!isLocked()) launchSync(PhoneSyncReason.MESSAGE_SENT) }
    fun onTurnFinished() {
        val prefs = engine.preferences.value
        if (isLocked() || !prefs.isOn || !prefs.takesChanges) return
        synchronized(debounceLock) {
            turnFinishedDebounceJob?.cancel()
            lateinit var timer: Job
            timer = scope.launch {
                delay(TURN_FINISHED_DEBOUNCE_MS)
                val shouldRun = synchronized(debounceLock) {
                    if (turnFinishedDebounceJob !== timer) false
                    else { turnFinishedDebounceJob = null; true }
                }
                if (shouldRun) scope.launch { runSync(PhoneSyncReason.TURN_FINISHED) }
            }
            turnFinishedDebounceJob = timer
        }
    }
    fun onPhoneChangesPush() { if (!isLocked()) { engine.sendStatusOnNextPass(); launchSync(PhoneSyncReason.PUSH) } }
    suspend fun checkPendingChanges(): PhoneSyncOutcome =
        if (engine.preferences.value.takesChanges) runSync(PhoneSyncReason.ASSISTANT_CHECK) else PhoneSyncOutcome.Off
    fun syncNow() { if (!isLocked()) launchSync(PhoneSyncReason.MANUAL, requireOn = false, reloadCalendars = true) }

    private fun launchSync(reason: PhoneSyncReason, requireOn: Boolean = true, reloadCalendars: Boolean = false) {
        if (isLocked() || (requireOn && !engine.preferences.value.isOn)) return
        scope.launch { runSync(reason); if (reloadCalendars) syncUi(reloadCalendars = true) }
    }

    suspend fun runSync(reason: PhoneSyncReason): PhoneSyncOutcome {
        if (isLocked()) return PhoneSyncOutcome.Unfinished
        val isAssistantCheck = reason == PhoneSyncReason.ASSISTANT_CHECK
        if (!isAssistantCheck) finishPendingDeletions()
        val prefs = engine.preferences.value
        val bound = prefs.destination
        if (!prefs.isOn || bound == null) return PhoneSyncOutcome.Off
        val active = destination()
        if (engine.state.value.pause == PhoneSyncPause.OtherDashboard && (active == null || active.dashboardId == bound.dashboardId)) {
            engine.notePause(null)
        }
        if (active == null) return PhoneSyncOutcome.Unfinished
        if (active.dashboardId != bound.dashboardId) {
            engine.notePause(PhoneSyncPause.OtherDashboard)
            return PhoneSyncOutcome.Paused(PhoneSyncPause.OtherDashboard)
        }
        val lastAttempt = engine.state.value.lastAttemptMillis
        if (reason in ROUTINE_REASONS && lastAttempt != null && (now() - lastAttempt) in 0 until ROUTINE_SPACING_MS) {
            return PhoneSyncOutcome.Unfinished
        }
        val outcome = engine.sync(waitForLock = !isAssistantCheck)
        if (outcome == PhoneSyncOutcome.Synced) describePhotos()
        return outcome
    }

    /**
     * Describes photos a few dozen at a time while Conduit is open, sending each lot as it's ready.
     * Beside the passes, not in them, so a photo Hermes asks for isn't held up by it.
     */
    private fun describePhotos() {
        if (!engine.preferences.value.photos) return
        synchronized(debounceLock) {
            if (photosJob?.isActive == true) return
            photosJob = scope.launch {
                while (isForeground() && !isLocked()) {
                    val pass = engine.describePhotos()
                    syncUi()
                    if (pass.changed && !isLocked() && isBoundDashboard()) engine.sync()
                    if (!pass.more) break
                    delay(PHOTOS_REST_MS)
                }
            }
        }
    }

    private fun isBoundDashboard(): Boolean = destination()?.dashboardId.let { it != null && it == engine.preferences.value.destination?.dashboardId }

    /** A small copy of a photo Hermes asks for, so the user sees it before Send. */
    suspend fun photoThumbnail(photoId: String): ImageBitmap? = photoSource.thumbnail(photoId, PHOTO_CARD_SIDE)?.asImageBitmap()

    private fun requestTo(dashboardId: String): DashboardRequest = bindHost(dashboardId) ?: throw BoundDestinationChangedException()

    suspend fun finishPendingDeletions() {
        if (isLocked()) return
        deletionMutex.withLock {
            if (isLocked()) return
            val active = destination() ?: return
            val matching = synchronized(pendingDeletionsLock) {
                pendingDeletions.filter { it.dashboardId == active.dashboardId }
            }
            if (matching.isEmpty()) return
            val confirmed = mutableSetOf<PhoneSyncPendingDeletion>()
            for (item in matching) {
                try {
                    requestTo(item.dashboardId).request("POST", "${PhoneSyncEngine.BASE}/wipe", item.profile, emptyList(), buildJsonObject { put("device_id", item.deviceId) })
                    confirmed += item
                } catch (e: DashboardHttpException) {
                    if (e.status == 404 && SealedHostClient.pluginOffRemedy(e.detail) == null) confirmed += item
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Retry on next connection.
                }
            }
            if (confirmed.isNotEmpty()) {
                synchronized(pendingDeletionsLock) {
                    savePendingDeletionsLocked(pendingDeletions.filterNot { it in confirmed })
                }
                syncUi()
            }
        }
    }

    private fun savePendingDeletionsLocked(items: List<PhoneSyncPendingDeletion>) {
        pendingDeletions = items
        if (items.isEmpty()) storage.remove(KEY_PENDING_DELETIONS)
        else storage.put(KEY_PENDING_DELETIONS, phoneStoreJson.encodeToString(items))
    }

    companion object {
        /** For one request, a photo of up to 1.4 MB included: a host that never answers must not hold up later passes, or turning off. */
        const val REQUEST_TIMEOUT_MS = 120_000L

        private const val KEY_PREFS = "phone.prefs"
        private const val KEY_STATE = "phone.state"
        private const val KEY_SESSION = "phone.key"
        private const val KEY_REMINDERS = "phone.reminders"
        private const val KEY_PENDING_DELETIONS = "phone.pendingDeletions"

        private val ROUTINE_REASONS = setOf(PhoneSyncReason.FOREGROUND, PhoneSyncReason.MESSAGE_SENT, PhoneSyncReason.CALENDAR_CHANGED)
        private const val ROUTINE_SPACING_MS = 30_000L
        private const val CALENDAR_CHANGE_DEBOUNCE_MS = 5_000L
        private const val TURN_FINISHED_DEBOUNCE_MS = 1_000L
        private const val PHOTOS_REST_MS = 10_000L
        private const val PHOTO_CARD_SIDE = 1_024
    }
}
