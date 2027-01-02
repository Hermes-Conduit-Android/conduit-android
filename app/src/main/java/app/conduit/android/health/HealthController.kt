package app.conduit.android.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
import app.conduit.android.location.HostCall
import app.conduit.android.location.LocationBinding
import app.conduit.android.location.SealedKeyStore
import app.conduit.android.location.SharingStorage
import app.conduit.android.location.StoredSealedKey
import app.conduit.android.location.SyncPause
import app.conduit.android.net.BoundDestinationChangedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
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
    /** The permissions Health Connect has granted this app; null before checked or when unavailable. */
    val granted: Set<String>? = null,
    /** Whether this phone's Health Connect supports background reads; null before checked or when unavailable. */
    val backgroundSupported: Boolean? = null,
    val destination: LocationBinding? = null,
    val syncing: Boolean = false,
    val lastError: String? = null,
    /** Turned off with the host's copy not confirmed deleted: it is deleted the next time the host is reachable. */
    val deletePending: Boolean = false,
) {
    val isOn: Boolean get() = preferences.isOn
    val pause: SyncPause? get() = sync.pause
    val hasBackgroundPermission: Boolean
        get() = granted?.contains(HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND) == true
    val backgroundSyncActive: Boolean
        get() = isOn && availability == HealthAvailability.AVAILABLE && backgroundSupported == true && hasBackgroundPermission
}

/**
 * Health sharing on this phone: keeps choices, reads Health Connect, and sends sealed
 * batches on request, at app open, and via [HealthSyncJobService] when background access
 * is granted.
 */
class HealthController internal constructor(
    private val scope: CoroutineScope,
    private val bindHost: (LocationBinding) -> HostCall?,
    private val destination: () -> LocationBinding?,
    private val deviceName: String,
    private val storage: SharingStorage,
    private val source: HealthDataSource,
    private val checkAvailability: () -> HealthAvailability,
    private val checkBackgroundSupported: () -> Boolean?,
    private val checkGrantedPermissions: suspend () -> Set<String>?,
    keys: SealedKeyStore = StoredSealedKey(storage, "health.key"),
    private val onScheduleChanged: () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        bindHost: (LocationBinding) -> HostCall?,
        destination: () -> LocationBinding?,
        deviceName: String,
        onScheduleChanged: () -> Unit = {},
        now: () -> Long = System::currentTimeMillis,
    ) : this(
        scope, bindHost, destination, deviceName, SharingStorage(context), HealthConnectSource(context),
        { readAvailability(context) }, { readBackgroundSupported(context) }, { readGrantedPermissions(context) },
        onScheduleChanged = onScheduleChanged, now = now,
    )

    private val mutex = Mutex()
    @Volatile private var activePassHost: HostCall? = null
    @Volatile private var activeSyncJob: Job? = null

    private val _state = MutableStateFlow(
        HealthUiState(
            preferences = HealthSyncPreferences.fromJson(storage.getJson("health.prefs")),
            sync = HealthSyncState.fromJson(storage.getJson("health.state")),
            availability = checkAvailability(),
            destination = destination(),
            deletePending = storage.get("health.deletePending") == "1",
        ),
    )
    val state: StateFlow<HealthUiState> = _state.asStateFlow()

    private val engine = HealthSyncEngine(
        keys = keys,
        host = HostCall { method, path, query, body ->
            val passHost = activePassHost ?: throw BoundDestinationChangedException()
            passHost.call(method, path, query, body)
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

    private fun isBoundActive(bound: LocationBinding): Boolean {
        val prefsDest = _state.value.preferences.destination
        val here = destination()
        return prefsDest == bound && here != null && bound.dashboardId == here.dashboardId && bound.profile == here.profile
    }

    private fun pinnedHostFor(bound: LocationBinding): HostCall? {
        if (!isBoundActive(bound)) return null
        val raw = bindHost(bound) ?: return null
        return HostCall { method, path, query, body ->
            if (!isBoundActive(bound)) throw BoundDestinationChangedException()
            val response = raw.call(method, path, query, body)
            if (!isBoundActive(bound)) throw BoundDestinationChangedException()
            response
        }
    }

    fun backgroundScheduleAction(): HealthSyncJobService.ScheduleAction = with(_state.value) {
        HealthSyncJobService.scheduleAction(
            isOn = isOn,
            available = checkAvailability() == HealthAvailability.AVAILABLE,
            backgroundSupported = backgroundSupported,
            backgroundGranted = granted?.let { HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in it },
        )
    }

    /** Updates the cached active destination and aborts an active pass if it is no longer bound. */
    fun onDestinationChanged() {
        val bound = _state.value.preferences.destination
        _state.update { it.copy(destination = destination()) }
        if (bound != null && !isBoundActive(bound)) activeSyncJob?.cancel()
    }

    private fun updateAvailability(avail: HealthAvailability): Boolean {
        if (avail != HealthAvailability.AVAILABLE) {
            _state.update { it.copy(availability = avail, backgroundSupported = null, granted = null, destination = destination()) }
            onScheduleChanged()
            return false
        }
        _state.update { it.copy(availability = avail, destination = destination()) }
        return true
    }

    private suspend fun probeBackgroundGrants(): Set<String>? {
        val bg = checkBackgroundSupported()
        // Read what Health Connect has granted either way: the UI and the phone guide need the
        // category grants even on a phone whose Health Connect has no background reads.
        val perms = checkGrantedPermissions()
        _state.update { s ->
            if (s.availability != HealthAvailability.AVAILABLE) s
            else s.copy(destination = destination(), backgroundSupported = bg ?: s.backgroundSupported, granted = perms ?: s.granted)
        }
        onScheduleChanged()
        return if (bg == true) perms else null
    }

    /** Reads what Health Connect has granted: call when Settings opens and after its permission screen closes. */
    fun refreshEnvironment() {
        if (!updateAvailability(checkAvailability())) return
        scope.launch { probeBackgroundGrants() }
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
        activeSyncJob?.cancel()
        scope.launch {
            mutex.withLock {
                val bound = _state.value.preferences.destination
                val passHost = if (deleteFromHost && bound != null) pinnedHostFor(bound) else null
                activePassHost = passHost
                val deleted = try { engine.turnOff(deleteFromHost && passHost != null) } finally { activePassHost = null }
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

    /** Background pass gated on live background + category read permissions; transient lookup errors keep the job. */
    suspend fun syncInBackground() {
        if (!updateAvailability(checkAvailability())) return
        val perms = probeBackgroundGrants() ?: return
        val prefs = _state.value.preferences
        val required = HealthConnectSource.categoryReadPermissionsFor(prefs.categories)
        if (prefs.isOn && HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in perms && required.isNotEmpty() && perms.containsAll(required)) {
            runSyncLocked(HealthSyncJobService.BACKGROUND_MIN_GAP_MS)
        }
    }

    private suspend fun runSyncLocked(minGapMs: Long) {
        if (!mutex.tryLock()) return
        val s = _state.value
        try {
            val bound = s.preferences.destination ?: return
            if (!s.isOn || s.availability != HealthAvailability.AVAILABLE || shouldSkipPass(s.sync.lastSyncMillis, now(), minGapMs)) return
            val passHost = pinnedHostFor(bound) ?: return
            activePassHost = passHost
            activeSyncJob = currentCoroutineContext()[Job]
            _state.update { it.copy(syncing = true) }
            val outcome = engine.sync(s.preferences, isStillBound = { isBoundActive(bound) && _state.value.preferences == s.preferences })
            _state.update {
                it.copy(syncing = false, lastError = if (outcome == HealthPassOutcome.Aborted) it.lastError else (outcome as? HealthPassOutcome.Failed)?.message)
            }
        } finally {
            activeSyncJob = null
            activePassHost = null
            _state.update { it.copy(syncing = false) }
            mutex.unlock()
        }
        // Sharing choices changed during the pass, which stopped it: go again with the new ones.
        if (_state.value.preferences != s.preferences) runSyncLocked(0L)
    }

    companion object {
        const val MIN_GAP_MS = 15 * 60 * 1000L
        const val REQUEST_TIMEOUT_MS = 30_000L

        internal fun shouldSkipPass(lastSyncMillis: Long?, nowMillis: Long, minGapMs: Long): Boolean =
            minGapMs > 0L && lastSyncMillis != null && (nowMillis - lastSyncMillis) in 0 until minGapMs

        internal fun readAvailability(context: Context): HealthAvailability = when (HealthConnectClient.getSdkStatus(context)) {
            HealthConnectClient.SDK_AVAILABLE -> HealthAvailability.AVAILABLE
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> HealthAvailability.NEEDS_INSTALL_OR_UPDATE
            else -> HealthAvailability.UNAVAILABLE
        }

        internal fun readBackgroundSupported(context: Context): Boolean? = runCatching {
            HealthConnectClient.getOrCreate(context).features
                .getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND) ==
                HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
        }.getOrNull()

        internal suspend fun readGrantedPermissions(context: Context): Set<String>? = runCatching {
            HealthConnectClient.getOrCreate(context).permissionController.getGrantedPermissions()
        }.getOrNull()
    }
}
