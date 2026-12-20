package app.conduit.android.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
import app.conduit.android.location.HostCall
import app.conduit.android.location.LocationBinding
import app.conduit.android.location.SharingStorage
import app.conduit.android.location.StoredSealedKey
import app.conduit.android.location.SyncPause
import app.conduit.android.push.DashboardRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Whether Health Connect can be read on this phone. */
enum class HealthAvailability { AVAILABLE, NEEDS_INSTALL_OR_UPDATE, UNAVAILABLE }

/** What Settings > Health shows. */
data class HealthUiState(
    val preferences: HealthSyncPreferences = HealthSyncPreferences(),
    val sync: HealthSyncState = HealthSyncState(),
    val availability: HealthAvailability = HealthAvailability.UNAVAILABLE,
    /** The permissions Health Connect has granted this app. */
    val granted: Set<String> = emptySet(),
    /** Whether this phone's Health Connect supports background reads; null before checked. */
    val backgroundSupported: Boolean? = null,
    val destination: LocationBinding? = null,
    val syncing: Boolean = false,
    val lastError: String? = null,
    /** Turned off with the host's copy not confirmed deleted: it is deleted the next time the host is reachable. */
    val deletePending: Boolean = false,
) {
    val isOn: Boolean get() = preferences.isOn
    val pause: SyncPause? get() = sync.pause
    val hasBackgroundPermission: Boolean get() = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in granted
}

/**
 * Health sharing on this phone: keeps choices, reads Health Connect, and sends sealed
 * batches on request, at app open, and via [HealthSyncJobService] when background access
 * is granted.
 */
class HealthController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val request: DashboardRequest,
    private val destination: () -> LocationBinding?,
    private val deviceName: String,
    private val onScheduleChanged: () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val storage = SharingStorage(context)
    private val mutex = Mutex()
    private val source = HealthConnectSource(context)

    private val _state = MutableStateFlow(
        HealthUiState(
            preferences = HealthSyncPreferences.fromJson(storage.getJson("health.prefs")),
            sync = HealthSyncState.fromJson(storage.getJson("health.state")),
            availability = availability(),
            destination = destination(),
            deletePending = storage.get("health.deletePending") == "1",
        ),
    )
    val state: StateFlow<HealthUiState> = _state.asStateFlow()

    private val engine = HealthSyncEngine(
        keys = StoredSealedKey(storage, "health.key"),
        host = HostCall { method, path, query, body ->
            request.request(method, path, _state.value.preferences.destination?.profile ?: destination()?.profile ?: "default", query, body)
        },
        source = source,
        deviceName = deviceName,
        initial = _state.value.sync,
        onState = { s ->
            storage.putJson("health.state", s.toJson())
            _state.update { it.copy(sync = s) }
        },
        now = now,
    )

    private fun availability(): HealthAvailability = when (HealthConnectClient.getSdkStatus(context)) {
        HealthConnectClient.SDK_AVAILABLE -> HealthAvailability.AVAILABLE
        HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> HealthAvailability.NEEDS_INSTALL_OR_UPDATE
        else -> HealthAvailability.UNAVAILABLE
    }

    private fun backgroundSupported(): Boolean = runCatching {
        HealthConnectClient.getOrCreate(context).features
            .getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND) ==
            HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
    }.getOrDefault(false)

    private suspend fun grantedPermissions(): Set<String> = runCatching {
        HealthConnectClient.getOrCreate(context).permissionController.getGrantedPermissions()
    }.getOrDefault(emptySet())

    fun canScheduleBackgroundSync(): Boolean = with(_state.value) {
        HealthSyncJobService.shouldSchedule(isOn, availability() == HealthAvailability.AVAILABLE, backgroundSupported, hasBackgroundPermission)
    }

    /** Reads what Health Connect has granted: call when Settings opens and after its permission screen closes. */
    fun refreshEnvironment() {
        val avail = availability()
        _state.update { it.copy(availability = avail, destination = destination()) }
        if (avail != HealthAvailability.AVAILABLE) { onScheduleChanged(); return }
        scope.launch {
            val bg = backgroundSupported()
            val perms = grantedPermissions()
            _state.update { it.copy(backgroundSupported = bg, granted = perms) }
            onScheduleChanged()
        }
    }

    private fun savePrefs(edit: (HealthSyncPreferences) -> HealthSyncPreferences) {
        _state.update { s ->
            val next = edit(s.preferences)
            storage.putJson("health.prefs", next.toJson())
            s.copy(preferences = next)
        }
    }

    /**
     * Turns sharing on for [categories] (the caller has the Health Connect permissions
     * and the consent), binding to the dashboard in use the first time. False when no
     * dashboard is signed in.
     */
    fun turnOn(categories: Set<HealthCategory>): Boolean {
        val bound = _state.value.preferences.destination ?: destination() ?: return false
        storage.remove("health.deletePending")
        _state.update { it.copy(deletePending = false) }
        savePrefs { it.copy(destination = bound, categories = categories) }
        onScheduleChanged()
        sync(force = true)
        return true
    }

    fun setCategories(categories: Set<HealthCategory>) {
        savePrefs { it.copy(categories = categories) }
        if (categories.isEmpty()) {
            turnOff(deleteFromHost = false)
        } else {
            onScheduleChanged()
            sync(force = true)
        }
    }

    fun setHistory(depth: HealthHistoryDepth) {
        savePrefs { it.copy(history = depth) }
        sync(force = true)
    }

    fun setOtherProfiles(on: Boolean) {
        savePrefs { it.copy(otherProfiles = on) }
        sync(force = true)
    }

    /** Stops sharing, and deletes this phone's data on the host first when asked. */
    fun turnOff(deleteFromHost: Boolean, done: (Boolean) -> Unit = {}) {
        scope.launch {
            mutex.withLock {
                val deleted = engine.turnOff(deleteFromHost)
                savePrefs { HealthSyncPreferences(history = it.history) }
                val pending = deleteFromHost && !deleted
                if (pending) storage.put("health.deletePending", "1") else storage.remove("health.deletePending")
                _state.update { it.copy(deletePending = pending, lastError = engine.lastError) }
                onScheduleChanged()
                done(deleted || !deleteFromHost)
            }
        }
    }

    /** Rechecks background grant for the scheduler and runs a pass if the last one is old enough. */
    fun onAppOpened() {
        if (_state.value.isOn) refreshEnvironment()
        sync(force = false)
    }

    /** One pass. [force] skips the 15 minute wait. */
    fun sync(force: Boolean) {
        val s = _state.value
        val minGapMs = if (force) 0L else MIN_GAP_MS
        if (!s.isOn || s.availability != HealthAvailability.AVAILABLE || shouldSkipPass(s.sync.lastSyncMillis, now(), minGapMs)) return
        scope.launch { runSyncLocked(minGapMs) }
    }

    /** Background pass gated on live background permission so SecurityException can't yield empty windows. */
    suspend fun syncInBackground() {
        val avail = availability()
        val ok = avail == HealthAvailability.AVAILABLE
        val bg = ok && backgroundSupported()
        val perms = if (bg) grantedPermissions() else emptySet()
        _state.update { it.copy(availability = avail, backgroundSupported = if (ok) bg else null, granted = if (bg) perms else it.granted) }
        onScheduleChanged()
        if (_state.value.isOn && bg && HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in perms) {
            runSyncLocked(HealthSyncJobService.BACKGROUND_MIN_GAP_MS)
        }
    }

    private suspend fun runSyncLocked(minGapMs: Long) {
        if (!mutex.tryLock()) return
        try {
            val s = _state.value
            val bound = s.preferences.destination
            val here = destination()
            if (!s.isOn || s.availability != HealthAvailability.AVAILABLE || shouldSkipPass(s.sync.lastSyncMillis, now(), minGapMs)) return
            if (bound == null || here == null || bound.dashboardId != here.dashboardId || bound.profile != here.profile) return
            _state.update { it.copy(syncing = true) }
            val outcome = engine.sync(s.preferences)
            _state.update { it.copy(syncing = false, lastError = (outcome as? HealthPassOutcome.Failed)?.message) }
        } finally {
            _state.update { it.copy(syncing = false) }
            mutex.unlock()
        }
    }

    companion object {
        const val MIN_GAP_MS = 15 * 60 * 1000L

        internal fun shouldSkipPass(lastSyncMillis: Long?, nowMillis: Long, minGapMs: Long): Boolean =
            minGapMs > 0L && lastSyncMillis != null && (nowMillis - lastSyncMillis) in 0 until minGapMs
    }
}
