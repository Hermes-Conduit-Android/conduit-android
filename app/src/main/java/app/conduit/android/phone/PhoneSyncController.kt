package app.conduit.android.phone

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import app.conduit.android.location.HostCall
import app.conduit.android.location.LocationBinding
import app.conduit.android.location.SealedHostClient
import app.conduit.android.location.SharingStorage
import app.conduit.android.location.StoredSealedKey
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.push.DashboardRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** UI snapshot for Settings > Calendar & phone and the confirmation overlay. */
data class PhoneUiState(
    val preferences: PhoneSyncPreferences = PhoneSyncPreferences(),
    val syncState: PhoneSyncState = PhoneSyncState(),
    val destination: PhoneSyncDestination? = null,
    val isSyncing: Boolean = false,
    val lastError: String? = null,
    val prompts: List<PhoneChangePrompt> = emptyList(),
    val autoAdded: PhoneAutoAdded? = null,
    val people: List<PhonePerson> = emptyList(),
    val peopleProblems: Map<String, PhonePersonProblem> = emptyMap(),
    val contactsAccess: PhoneContactsAccess = PhoneContactsAccess.DENIED,
    val alarms: List<PhoneAlarmRecord> = emptyList(),
    val focus: PhoneFocusSnapshot? = null,
    val manualFocus: PhoneFocusSnapshot? = null,
    val systemDndActive: Boolean = false,
    val canScheduleExactAlarms: Boolean = true,
) {
    val isOn: Boolean get() = preferences.isOn
    val pause: PhoneSyncPause? get() = syncState.pause
}

/** Decoupled hooks for `ChatViewModel`, `PushNotifier`, `IncomingCalls`, and `ContactCard`. */
object PhoneSyncHooks {
    @Volatile var messageSent: (() -> Unit)? = null
    @Volatile var onPhoneChangesPush: (() -> Unit)? = null
    @Volatile var shouldHoldIncomingCalls: (() -> Boolean)? = null
    @Volatile var pickedPeopleState: (() -> StateFlow<PhoneUiState>)? = null
}

/** App-scoped controller wiring [PhoneSyncEngine] to the four Android phone services and active dashboard. */
class PhoneSyncController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val request: DashboardRequest,
    private val destination: () -> LocationBinding?,
    private val deviceName: String,
    private val isForeground: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val storage = SharingStorage(context)
    val alarmSource = AndroidPhoneAlarmSource(context, storage)
    val statusSource = AndroidPhoneStatusSource(context)
    val focusStore = PhoneFocusStore(context, storage, now)
    val contactsSource = AndroidContactsPhoneSource(context)
    val shortcutRunner = AndroidShortcutRunner(context = context, isForeground = isForeground)

    private val _state = MutableStateFlow(PhoneUiState())
    val state: StateFlow<PhoneUiState> = _state.asStateFlow()

    private var exactAlarmWasAuthorized = alarmSource.authorized

    val engine: PhoneSyncEngine = PhoneSyncEngine(
        keys = StoredSealedKey(storage, "phone.key"),
        host = HostCall { method, path, query, body ->
            val profile = engine.preferences.destination?.profile ?: activeDestination()?.profile ?: "default"
            request.request(method, path, profile, query, body)
        },
        statusSource = statusSource,
        alarmSource = alarmSource,
        contactsSource = contactsSource,
        shortcutRunner = shortcutRunner,
        focusProvider = { focusStore.currentSnapshot() },
        deviceName = deviceName,
        initialPreferences = storage.readObj(PhoneSyncPreferences.STORAGE_KEY) ?: PhoneSyncPreferences(),
        initialState = storage.readObj(PhoneSyncState.STORAGE_KEY) ?: PhoneSyncState(),
        initialPeople = PhonePeopleStore.load(storage),
        onPreferences = { storage.writeObj(PhoneSyncPreferences.STORAGE_KEY, it); publishState() },
        onState = { storage.writeObj(PhoneSyncState.STORAGE_KEY, it); publishState() },
        onPeople = { PhonePeopleStore.save(storage, it); publishState() },
        onPromptsChanged = { publishState() },
        asyncScope = scope,
        now = now,
    )

    private val dndReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action == NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED) {
                syncIf(engine.preferences.focus, PhoneSyncReason.FOCUS_CHANGED)
            }
        }
    }

    init {
        engine.onRanWithoutAsking = { runSyncInternal(PhoneSyncReason.ANSWERED) }
        val filter = IntentFilter(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) context.registerReceiver(dndReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("UnspecifiedRegisterReceiverFlag") context.registerReceiver(dndReceiver, filter)
        }
        publishState()
    }

    private fun activeDestination(): PhoneSyncDestination? =
        destination()?.let { PhoneSyncDestination(it.dashboardId, it.profile, it.host) }

    private fun syncIf(enabled: Boolean, reason: PhoneSyncReason = PhoneSyncReason.MANUAL) {
        publishState()
        if (engine.preferences.isOn && enabled) runSync(reason)
    }

    fun shouldHoldIncomingCalls(): Boolean =
        engine.preferences.isOn && engine.preferences.focus && focusStore.shouldHoldIncomingCalls()

    fun refreshEnvironment() {
        val nowAuthorized = alarmSource.authorized
        if (nowAuthorized && !exactAlarmWasAuthorized) alarmSource.rescheduleAll(now())
        exactAlarmWasAuthorized = nowAuthorized
        publishState()
        if (engine.preferences.contacts) scope.launch { engine.refreshPeople(); publishState() }
    }

    fun onSignedOut() {
        engine.clearTransientUi()
        publishState()
    }

    fun onDashboardChanged() {
        engine.clearTransientUi()
        publishState()
        scope.launch { drainPendingDeletion() }
    }

    /** Wipes bound phone key, preferences, focus, sync state, and pending deletions when a dashboard is removed. */
    fun forgetDashboard(dashboardId: String) {
        PhoneSyncPendingDeletion.owed(storage, dashboardId)?.let { PhoneSyncPendingDeletion.clear(storage, it) }
        val bound = engine.preferences.destination?.dashboardId == dashboardId ||
            engine.state.destination?.dashboardId == dashboardId
        if (!bound) return
        focusStore.clear()
        engine.clearForForgottenDashboard()
        publishState()
        scope.launch {
            engine.turnOff(deleteFromHost = false)
            publishState()
        }
    }

    fun updatePreferences(edit: (PhoneSyncPreferences) -> PhoneSyncPreferences) {
        val current = engine.preferences
        val updated = edit(current).let { next ->
            if (next.destination == null && next.sharesAnything) next.copy(destination = activeDestination()) else next
        }
        if (updated.destination == null && updated.sharesAnything) return
        if (current.isOn && !updated.sharesAnything) { turnOff(deleteFromHost = true); return }
        engine.savePreferences(updated)
        if (updated.isOn) runSync(PhoneSyncReason.MANUAL)
    }

    fun turnOff(deleteFromHost: Boolean, onDone: (Boolean) -> Unit = {}) {
        scope.launch {
            val dest = engine.preferences.destination
            val deviceId = engine.state.deviceId
            val sameDashboard = dest != null && dest.dashboardId == activeDestination()?.dashboardId
            focusStore.clear()
            engine.savePreferences(PhoneSyncPreferences())
            val deleted = engine.turnOff(
                deleteFromHost = deleteFromHost && sameDashboard,
                wipeCall = if (deleteFromHost && sameDashboard) {
                    { devId ->
                        request.request("POST", "${PhoneSyncEngine.BASE}/wipe", dest.profile, emptyList(), buildJsonObject { put("device_id", devId) })
                    }
                } else null,
            )
            if (deleteFromHost && !deleted && dest != null) {
                PhoneSyncPendingDeletion.save(storage, PhoneSyncPendingDeletion(dest.dashboardId, dest.profile, deviceId))
            }
            publishState()
            onDone(deleted || !deleteFromHost)
        }
    }

    fun runSync(reason: PhoneSyncReason) { scope.launch { runSyncInternal(reason) } }

    private suspend fun runSyncInternal(reason: PhoneSyncReason) {
        drainPendingDeletion()
        val prefs = engine.preferences
        val bound = prefs.destination ?: return
        if (!prefs.isOn) return
        val active = activeDestination() ?: return
        if (active.dashboardId != bound.dashboardId) { engine.note(PhoneSyncPause.OtherDashboard); return }
        if (engine.state.pause == PhoneSyncPause.OtherDashboard) engine.note(null)
        if ((reason == PhoneSyncReason.FOREGROUND || reason == PhoneSyncReason.MESSAGE_SENT) &&
            now() - (engine.state.lastAttemptMs ?: 0L) < QUIET_SPACING_MS
        ) return
        _state.update { it.copy(isSyncing = true) }
        try {
            if (engine.sync() == PhoneSyncEngine.Outcome.Unfinished) engine.sync()
        } finally { _state.update { it.copy(isSyncing = false) }; publishState() }
    }

    private suspend fun drainPendingDeletion() {
        val active = activeDestination() ?: return
        val owed = PhoneSyncPendingDeletion.owed(storage, active.dashboardId) ?: return
        try {
            request.request("POST", "${PhoneSyncEngine.BASE}/wipe", owed.profile, emptyList(), buildJsonObject { put("device_id", owed.deviceId) })
            PhoneSyncPendingDeletion.clear(storage, owed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DashboardHttpException) {
            if (e.status == 404 && SealedHostClient.pluginOffRemedy(e.detail) == null) PhoneSyncPendingDeletion.clear(storage, owed)
        } catch (_: Throwable) {
            // Still offline; retry on next connect/open.
        }
    }

    fun onAppOpened() { publishState(); runSync(PhoneSyncReason.FOREGROUND) }
    fun onMessageSent() { if (engine.preferences.isOn) runSync(PhoneSyncReason.MESSAGE_SENT) }
    fun onPhoneChangesPush() { if (engine.preferences.isOn) { engine.sendStatusOnNextPass(); runSync(PhoneSyncReason.PUSH) } }
    fun onShortcutCallback(uriString: String): Boolean = shortcutRunner.handleCallback(uriString)

    fun answerPrompt(prompt: PhoneChangePrompt, approve: Boolean) {
        scope.launch { engine.answer(prompt, approve); runSyncInternal(PhoneSyncReason.ANSWERED) }
    }

    fun undoAutoAdded() { scope.launch { engine.undoAutoAdded(); runSyncInternal(PhoneSyncReason.MANUAL) } }
    fun dismissAutoAdded() = engine.dismissAutoAdded()

    fun setManualFocus(active: Boolean, label: String?, holdCalls: Boolean) {
        focusStore.saveManual(active, label, holdCalls)
        syncIf(engine.preferences.focus, PhoneSyncReason.FOCUS_CHANGED)
    }

    fun cancelAlarm(id: String) {
        runCatching { alarmSource.cancel(id) }
        syncIf(engine.preferences.alarms)
    }

    fun onAlarmsChanged() = syncIf(engine.preferences.alarms)

    fun pickContact(uri: Uri) {
        scope.launch {
            val person = contactsSource.readPickedContactUri(uri) ?: return@launch
            engine.savePeople(PhonePeopleStore.merging(listOf(person), engine.people))
            if (engine.preferences.isOn && engine.preferences.contacts) runSyncInternal(PhoneSyncReason.MANUAL)
        }
    }

    fun updatePersonRelation(personId: String, relation: String) {
        val clean = relation.trim().take(PhonePerson.RELATION_LENGTH).takeIf { it.isNotEmpty() }
        engine.savePeople(engine.people.map { if (it.id == personId) it.copy(relation = clean) else it })
        syncIf(engine.preferences.contacts)
    }

    fun removePerson(personId: String) {
        engine.savePeople(engine.people.filterNot { it.id == personId })
        syncIf(engine.preferences.contacts)
    }

    fun addOrUpdateShortcut(shortcut: PhoneShortcut) = updatePreferences { p ->
        p.copy(shortcutList = (p.shortcutList.filterNot { it.id == shortcut.id } + shortcut).take(PhoneShortcut.MAXIMUM))
    }

    fun removeShortcut(shortcutId: String) = updatePreferences { p ->
        p.copy(shortcutList = p.shortcutList.filterNot { it.id == shortcutId })
    }

    private fun publishState() { _state.value = buildUiState(_state.value.isSyncing) }

    private fun buildUiState(isSyncing: Boolean = false): PhoneUiState = PhoneUiState(
        preferences = engine.preferences, syncState = engine.state, destination = activeDestination(),
        isSyncing = isSyncing, lastError = engine.lastError, prompts = engine.prompts, autoAdded = engine.autoAdded,
        people = engine.people, peopleProblems = engine.peopleProblems, contactsAccess = contactsSource.access,
        alarms = alarmSource.activeRecords(now()), focus = focusStore.currentSnapshot(),
        manualFocus = focusStore.manualSnapshot(),
        systemDndActive = focusStore.isSystemDndActive(), canScheduleExactAlarms = alarmSource.authorized,
    )

    companion object {
        private const val QUIET_SPACING_MS = 30_000L
    }
}
