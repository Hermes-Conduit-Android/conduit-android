package app.conduit.android.location

import android.content.Context
import app.conduit.android.data.tr
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.push.DashboardRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import java.io.IOException
import java.time.ZoneId

/** What Settings > Location shows. */
data class LocationUiState(
    val config: LocationSharedConfig = LocationSharedConfig(),
    val sync: LocationSyncState = LocationSyncState(),
    val lastError: String? = null,
    /** The dashboard and profile Conduit is signed in to now; sharing goes only to the one it was bound to. */
    val destination: LocationBinding? = null,
    val hostStatus: LocationHostStatus? = null,
    val hostFailed: Boolean = false,
    val reads: List<LocationRead> = emptyList(),
    val rules: List<LocationRule> = emptyList(),
    val busy: Boolean = false,
    val access: LocationFixProvider.Access = LocationFixProvider.Access.NONE,
    /** Whether Android lets Conduit use location all the time (Walking past needs it). */
    val backgroundGranted: Boolean = false,
    /** Whether this phone may watch shops for Pulse now. */
    val watchesSpots: Boolean = false,
    /** Whether the saved places use every geofence Android lets Conduit watch. */
    val spotRoomFull: Boolean = false,
) {
    /** Sharing is bound to a dashboard or profile other than the one in use. */
    val boundElsewhere: Boolean
        get() = config.binding != null && destination != null && config.binding != destination &&
            (config.binding.dashboardId != destination.dashboardId || config.binding.profile != destination.profile)
}

/**
 * Location sharing on this phone (iOS `LocationSharingController`): keeps the
 * choices and saved places, takes a fix when a layer allows it, and sends it sealed
 * through [LocationSyncEngine].
 *
 * Android has no background following in this build, so the background layer sends a
 * fix when Conduit opens and saved-place arrivals and visits are not watched yet; with
 * location allowed all the time, Walking past's geofences do watch for shops (see
 * TODO.md).
 *
 * Written in a cloud sandbox without an Android SDK: not compiled.
 */
class LocationController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val request: DashboardRequest,
    private val destination: () -> LocationBinding?,
    private val deviceName: String,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val storage = SharingStorage(context)
    private val provider = LocationFixProvider(context)
    private val mutex = Mutex()
    private val keys = StoredSealedKey(storage, "location.key")

    /** Walking past: the shops Pulse asked this phone to watch. */
    private val spots = PulseSpotWatcher(
        initialState = PulseSpotState.fromJson(storage.getJson("location.spots")),
        search = GeocoderSpotSearch(context),
        monitor = GeofenceSpotMonitor(context),
        save = { storage.putJson("location.spots", it.toJson()) },
        now = now,
        scope = scope,
    )

    private val unsentLock = Any()
    /** Shop entries waiting for the next batch (newest few, like iOS's unsent queue). */
    private var unsentSpotEntries: List<LocationSpotEntry> =
        (storage.getJson("location.spotsUnsent") as? JsonArray)
            ?.mapNotNull { LocationSpotEntry.fromStoredJson(it) }.orEmpty()

    @Volatile
    private var lastKnownFix: LocationRawFix? = null

    /** How many times shop watching was forgotten, and that count when the batch now being sent was built. */
    @Volatile
    private var spotsForgotten = 0

    @Volatile
    private var spotsSentAt = 0

    /** Whether shops could be watched at the last reconfigure (null before the first). */
    private var spotsAllowedBefore: Boolean? = null

    /** The dashboard in use at the last [refreshEnvironment], so signing out of the bound one drops unsent shop entries. */
    private var lastDestinationId: String? = null

    private val spotMutex = Mutex()

    /** The entry [PulseSpotWatcher.entered] fired during the handle under way, if any. */
    private var pendingEntered: Pair<PulseSpotState.Spot, Long>? = null

    private val _state = MutableStateFlow(
        LocationUiState(
            config = LocationSharedConfig.fromJson(storage.getJson("location.config")),
            sync = LocationSyncStore.load(storage),
            destination = destination(),
            access = provider.access(),
            backgroundGranted = provider.backgroundGranted(),
        ),
    )
    val state: StateFlow<LocationUiState> = _state.asStateFlow()

    private val engine = LocationSyncEngine(
        keys = keys,
        host = HostCall { method, path, query, body ->
            request.request(method, path, _state.value.config.binding?.profile ?: destination()?.profile ?: "default", query, body)
        },
        deviceName = deviceName,
        initial = _state.value.sync,
        onState = { s ->
            LocationSyncStore.save(storage, s)
            _state.update { it.copy(sync = s) }
        },
        now = now,
    )

    init {
        engine.onSpotsReply = { watches -> takeSpotsReply(watches) }
        spots.entered = { spot, atMillis -> pendingEntered = spot to atMillis }
        spots.privatePlaces = { _state.value.config.places.filter { it.isPrivate } }
        refreshEnvironment()
    }

    /**
     * Whether this phone may watch shops for Pulse: background sharing at
     * Precise (a shop's name and how far the phone was from it say as much as
     * a precise fix), with fine and all-the-time location, not paused.
     */
    val watchesSpots: Boolean
        get() {
            val c = _state.value.config
            return c.binding != null &&
                c.settings.backgroundPrecision == LocationPrecision.PRECISE &&
                c.settings.shares(LocationFixSource.PLACE, now()) &&
                provider.access() == LocationFixProvider.Access.PRECISE &&
                provider.backgroundGranted()
        }

    /** Call when Settings opens or the app resumes: the permission and the dashboard in use may have changed. */
    fun refreshEnvironment() {
        val newDestination = destination()
        val previousId = lastDestinationId
        val boundId = _state.value.config.binding?.dashboardId
        // Signed out of (or switched away from) the dashboard sharing is bound
        // to: unsent shop entries aren't sent under whoever signs in next.
        val signedOutOfBound = previousId != null && boundId != null &&
            previousId == boundId && newDestination?.dashboardId != previousId
        lastDestinationId = newDestination?.dashboardId
        _state.update {
            it.copy(
                destination = newDestination,
                access = provider.access(),
                backgroundGranted = provider.backgroundGranted(),
            )
        }
        if (signedOutOfBound) forgetSpots()
        reconfigureSpots()
    }

    /**
     * Shops may be watched differently than they were (settings, permission
     * or saved places changed): reconfigures the watcher, drops unsent shop
     * entries while it may not watch, and sends a settings-only batch right
     * when watching becomes allowed so the host replies with its list.
     * [sendFlush] is false when the caller (a settings change) sends anyway.
     */
    fun reconfigureSpots(sendFlush: Boolean = true) {
        val watchingNow = watchesSpots
        val allowedBefore = spotsAllowedBefore
        spots.configure(enabled = watchingNow, savedPlaces = _state.value.config.places.size)
        if (!watchingNow) clearUnsentSpotEntries()
        _state.update { s ->
            s.copy(
                watchesSpots = watchingNow,
                spotRoomFull = s.config.places.size >= PulseSpotWatcher.CONDITION_LIMIT,
                backgroundGranted = provider.backgroundGranted(),
                access = provider.access(),
            )
        }
        spotsAllowedBefore = watchingNow
        if (watchingNow && allowedBefore == false && sendFlush) {
            scope.launch { flush(force = true) }
        }
    }

    /**
     * Stops watching shops now (Walking past or Where you are turned off in
     * Settings > Pulse), and drops the entries waiting to be sent. A reply
     * still coming to a batch sent before this no longer lands.
     */
    fun forgetSpots() {
        spotsForgotten++
        spots.forget()
        clearUnsentSpotEntries()
    }

    /** The host's spots reply to a batch: taken unless forgetting since landed in between. */
    private fun takeSpotsReply(watches: List<LocationSpotWatch>) {
        if (spotsSentAt != spotsForgotten) return
        spots.replied(watches, lastKnownFix)
    }

    private fun change(edit: (LocationSharedConfig) -> LocationSharedConfig) {
        _state.update { s ->
            val next = edit(s.config).let { it.copy(settingsPending = true) }
            storage.putJson("location.config", next.toJson())
            s.copy(config = next)
        }
        reconfigureSpots(sendFlush = false)
        scope.launch { flush() }
    }

    // region Choices

    /** Turns a layer on (the caller has the consent and the permission) or off. Binds to the dashboard in use the first time. */
    fun setLayer(talking: Boolean? = null, background: Boolean? = null): Boolean {
        val bound = _state.value.config.binding
        val bindTo = bound ?: destination()
        if ((talking == true || background == true) && bindTo == null) return false
        change { c ->
            val s = c.settings
            c.copy(
                binding = c.binding ?: bindTo,
                settings = s.copy(talking = talking ?: s.talking, background = background ?: s.background),
            )
        }
        return true
    }

    fun setPrecision(talking: LocationPrecision? = null, background: LocationPrecision? = null) = change { c ->
        c.copy(settings = c.settings.copy(talkingPrecision = talking ?: c.settings.talkingPrecision, backgroundPrecision = background ?: c.settings.backgroundPrecision))
    }

    fun setRetention(days: Int) = change { it.copy(settings = it.settings.copy(retentionDays = days)) }

    /** Pauses until [untilMillis] ([LocationSharingSettings.FOREVER] for "until I turn it back on"), or resumes with null. */
    fun pause(untilMillis: Long?) = change { it.copy(settings = it.settings.copy(pausedUntilMillis = untilMillis)) }

    fun setOtherProfiles(on: Boolean) = change { it.copy(settings = it.settings.copy(otherProfiles = on, otherProfilesChosen = true)) }

    fun setMapsHost(on: Boolean) = change { it.copy(settings = it.settings.copy(mapsHost = on)) }

    // endregion

    // region Saved places

    fun savePlace(place: LocationSavedPlace) = change { c ->
        val normalized = place.normalized()
        val places = c.places.filter { it.id != normalized.id } + normalized
        c.copy(places = places.take(LocationSavedPlace.MAX_COUNT))
    }

    fun removePlace(id: String) = change { c -> c.copy(places = c.places.filter { it.id != id }) }

    /** The position the "Use my current location" button fills in; null when there is none. */
    suspend fun currentPosition(): LocationRawFix? = provider.currentFix()
        .also { fix -> if (fix != null) lastKnownFix = fix }
        .also { refreshEnvironment() }

    // endregion

    // region Walking past

    private fun saveUnsentSpotEntries() {
        synchronized(unsentLock) {
            storage.putJson(
                "location.spotsUnsent",
                JsonArray(unsentSpotEntries.map { it.toStoredJson() }),
            )
        }
    }

    private fun keepSpotEntry(entry: LocationSpotEntry) {
        synchronized(unsentLock) {
            if (unsentSpotEntries.any { it.id == entry.id }) return
            unsentSpotEntries = (unsentSpotEntries + entry)
                .sortedBy { it.atMillis }
                .takeLast(LocationSpotEntry.MAX_UNSENT)
        }
        saveUnsentSpotEntries()
    }

    private fun removeSentSpotEntries(ids: Set<String>) {
        synchronized(unsentLock) {
            unsentSpotEntries = unsentSpotEntries.filter { it.id !in ids }
        }
        saveUnsentSpotEntries()
    }

    private fun clearUnsentSpotEntries() {
        synchronized(unsentLock) {
            if (unsentSpotEntries.isEmpty()) return
            unsentSpotEntries = emptyList()
        }
        saveUnsentSpotEntries()
    }

    private fun unsentSpotEntriesSnapshot(): List<LocationSpotEntry> =
        synchronized(unsentLock) { unsentSpotEntries.toList() }

    /**
     * A geofence transition for a watched shop (called from
     * [SpotGeofenceReceiver] through [LocationHooks.spotTransition], or
     * straight off the application in a cold process).
     */
    fun spotTransition(identifier: String, entered: Boolean, atMillis: Long): Job = scope.launch {
        spotTransitionSuspended(identifier, entered, atMillis)
    }

    private suspend fun spotTransitionSuspended(identifier: String, entered: Boolean, atMillis: Long) {
        spotMutex.withLock {
            pendingEntered = null
            spots.handle(identifier, entered, atMillis)
            val fired = pendingEntered ?: return@withLock
            pendingEntered = null
            handleSpotEntered(fired.first, fired.second)
        }
    }

    /**
     * The phone came within a watched shop's circle: a fresh fix says how far
     * from it the phone was then, and the entry goes now. Nothing inside a
     * private place.
     */
    private suspend fun handleSpotEntered(spot: PulseSpotState.Spot, atMillis: Long) {
        if (!watchesSpots) return
        val forgotten = spotsForgotten
        val fresh = provider.currentFix()
        fresh?.let { lastKnownFix = it }
        // Nothing from inside a private place: without a fresh fix the last
        // known one decides, and with neither nothing is sent.
        val checked = fresh ?: lastKnownFix ?: return
        if (LocationPrecisionRules.containingPrivatePlace(checked, _state.value.config.places) != null) return
        val entry = LocationSpotEntry(
            spotId = spot.watchId,
            name = spot.name,
            atMillis = atMillis,
            fixAtMillis = fresh?.timestampMillis,
            distance = fresh?.let { spot.distanceTo(it.latitude, it.longitude) },
            accuracy = fresh?.accuracy,
            speed = fresh?.speed?.takeIf { it >= 0 },
            radius = spot.radius,
        )
        // Walking past may have been turned off, or the shop dropped, while the fix came.
        if (spotsForgotten != forgotten || !watchesSpots) return
        val watcherState = spots.state
        if (watcherState.watches.none { it.id == spot.watchId } ||
            watcherState.spots.none { it.id == spot.id }
        ) {
            return
        }
        keepSpotEntry(entry)
        fresh?.let { spots.moved(it) }
        flush(force = true)
    }

    // endregion

    // region Sending

    /** A message was just sent from Conduit: the talking layer's fix. A fix sent in the last five minutes answers it. */
    fun onMessageSent() {
        scope.launch { takeAndSend(LocationFixSource.MESSAGE, reuseWithinMs = MESSAGE_FIX_REUSE_MS) }
    }

    /** Conduit opened or came back: the background layer's fix, and any choice the host hasn't had yet. */
    fun onAppOpened() {
        scope.launch {
            refreshEnvironment()
            if (_state.value.config.settingsPending) flush()
            takeAndSend(LocationFixSource.APP, reuseWithinMs = APP_FIX_REUSE_MS)
        }
    }

    private fun mayTalkToHost(): Boolean {
        val s = _state.value
        val bound = s.config.binding ?: return false
        val here = destination() ?: return false
        return bound.dashboardId == here.dashboardId && bound.profile == here.profile
    }

    /**
     * Sends the choices (and saved places the host lacks) with no fix: "off" and
     * "paused" matter most. With [force] it sends anyway — the settings-only
     * batch that brings back the host's shops to watch, or a shop entry that
     * must go now; while watching shops, every batch carries the unsent
     * entries (even none) so the host answers with its list.
     */
    suspend fun flush(force: Boolean = false) = mutex.withLock {
        sendBatchLocked(fixRecord = null, settingsOnly = true, force = force, clearPendingOnRefused = true)
    }

    /** Sends a settings-only batch now, so a host that just had Walking past turned on replies with its list. */
    fun flushSettingsOnly() {
        scope.launch { flush(force = true) }
    }

    /**
     * Builds and sends one batch; the caller holds [mutex]. The unsent shop
     * entries it carried are dropped once the host has them (or refuses the
     * batch as it is, on a settings-only send, where retrying wouldn't help).
     */
    private suspend fun sendBatchLocked(
        fixRecord: LocationFixRecord?,
        settingsOnly: Boolean,
        force: Boolean,
        clearPendingOnRefused: Boolean,
    ): SendOutcome {
        val c = _state.value.config
        if (c.binding == null || !mayTalkToHost()) return SendOutcome.FAILED
        if (settingsOnly && !force && !c.settingsPending) return SendOutcome.FAILED
        val watchingNow = watchesSpots
        if (!watchingNow) clearUnsentSpotEntries()
        val pendingEntries = if (watchingNow) unsentSpotEntriesSnapshot() else emptyList()
        // Remembered until a batch with these choices reaches the host, so a
        // forced settings-only send that fails is retried by the next flush.
        if (settingsOnly && !c.settingsPending) {
            val updated = c.copy(settingsPending = true)
            storage.putJson("location.config", updated.toJson())
            _state.update { it.copy(config = updated) }
        }
        val sentConfig = _state.value.config
        spotsSentAt = spotsForgotten
        val batch = LocationBatch(
            sentAtMillis = now(),
            settings = sentConfig.settings,
            zone = ZoneId.systemDefault(),
            approximateOnly = sentConfig.approximateOnly,
            knownPlaces = sentConfig.places,
            fix = fixRecord,
            spotEntries = if (watchingNow) pendingEntries else null,
            spotsRoom = if (watchingNow) spots.room else null,
        )
        val outcome = engine.send(batch, sentConfig)
        if (outcome == SendOutcome.SENT && pendingEntries.isNotEmpty()) {
            removeSentSpotEntries(pendingEntries.map { it.id }.toSet())
        }
        val current = _state.value.config
        if (current.settingsPending && current.settings == sentConfig.settings &&
            current.places == sentConfig.places &&
            (outcome == SendOutcome.SENT || (clearPendingOnRefused && outcome == SendOutcome.REFUSED))
        ) {
            markSent()
        }
        _state.update { it.copy(lastError = engine.lastError, access = provider.access()) }
        return outcome
    }

    private fun markSent() {
        _state.update { s ->
            val next = s.config.copy(settingsPending = false)
            storage.putJson("location.config", next.toJson())
            s.copy(config = next)
        }
    }

    private suspend fun takeAndSend(source: LocationFixSource, reuseWithinMs: Long) = mutex.withLock {
        val c = _state.value.config
        if (c.binding == null || !c.settings.shares(source, now()) || !mayTalkToHost()) return@withLock
        val last = engine.state.lastFixSentMillis
        if (last != null && now() - last in 0 until reuseWithinMs && !c.settingsPending) return@withLock
        val access = provider.access()
        if (access == LocationFixProvider.Access.NONE) {
            _state.update { it.copy(access = access) }
            return@withLock
        }
        val raw = provider.currentFix() ?: return@withLock
        lastKnownFix = raw
        // Any fix may move the shops watched along (Walking past).
        spots.moved(raw)
        val approximate = access == LocationFixProvider.Access.APPROXIMATE
        val precision = c.settings.precisionFor(source)
        val area = if (precision != LocationPrecision.PLACES) provider.area(raw.latitude, raw.longitude) else null
        if (c.approximateOnly != approximate) {
            val updated = c.copy(approximateOnly = approximate)
            storage.putJson("location.config", updated.toJson())
            _state.update { it.copy(config = updated) }
        }
        sendBatchLocked(
            fixRecord = LocationFixRecord(source = source, raw = raw, area = area),
            settingsOnly = false,
            force = false,
            clearPendingOnRefused = false,
        )
    }

    // endregion

    // region The host's side

    /** What the host says about this phone's location data: its status, the read log and the place rules. */
    fun refreshHost() {
        val c = _state.value.config
        if (c.binding == null || !mayTalkToHost()) return
        scope.launch {
            _state.update { it.copy(busy = true) }
            try {
                val status = engine.status(c.deviceId)
                val reads = runCatching { engine.reads() }.getOrDefault(emptyList())
                val rules = runCatching { engine.rules() }.getOrDefault(emptyList())
                _state.update { it.copy(hostStatus = status, reads = reads, rules = rules, hostFailed = false, busy = false) }
            } catch (e: IOException) {
                _state.update { it.copy(hostFailed = true, busy = false) }
            }
        }
    }

    fun deleteRule(id: String) {
        scope.launch {
            try {
                engine.deleteRule(id)
                _state.update { s -> s.copy(rules = s.rules.filter { it.id != id }) }
            } catch (e: IOException) {
                _state.update { it.copy(lastError = if (e is DashboardHttpException) dashboardErrorMessage(e) else tr("Couldn't reach the host.")) }
            }
        }
    }

    /**
     * Deletes this phone's location data on the host, or everything the profile has, and
     * ends sharing. [done] gets whether the host confirmed it.
     */
    fun deleteFromHost(everything: Boolean, done: (Boolean) -> Unit = {}) {
        val c = _state.value.config
        scope.launch {
            _state.update { it.copy(busy = true) }
            val ok = try {
                if (c.binding != null && mayTalkToHost()) engine.wipe(c.deviceId, everything)
                true
            } catch (e: IOException) {
                _state.update { it.copy(lastError = if (e is DashboardHttpException) dashboardErrorMessage(e) else tr("Couldn't reach the host.")) }
                false
            }
            if (ok) {
                val next = c.unbound()
                storage.putJson("location.config", next.toJson())
                _state.update { it.copy(config = next, hostStatus = null, reads = emptyList(), rules = emptyList(), busy = false) }
                // Unbound: the unsent shop entries go with the rest, and the
                // shops' geofences are emptied.
                forgetSpots()
                reconfigureSpots(sendFlush = false)
            } else {
                _state.update { it.copy(busy = false) }
            }
            done(ok)
        }
    }

    // endregion

    companion object {
        /** A fix sent this recently answers a message (iOS `messageFixReuseAge`). */
        const val MESSAGE_FIX_REUSE_MS = 5 * 60 * 1000L

        /** Opening Conduit sends a fix at most this often. */
        const val APP_FIX_REUSE_MS = 15 * 60 * 1000L
    }
}

/** The sync state in [SharingStorage]. */
internal object LocationSyncStore {
    fun load(storage: SharingStorage): LocationSyncState {
        val obj = storage.getJson("location.sync") as? kotlinx.serialization.json.JsonObject ?: return LocationSyncState()
        return LocationSyncState(
            generation = obj.string("generation"),
            placesDigest = obj.string("placesDigest"),
            lastSentMillis = obj.long("lastSent"),
            lastFixSentMillis = obj.long("lastFixSent"),
            lastFixSource = LocationFixSource.entries.firstOrNull { it.wire == obj.string("lastFixSource") },
            lastAttemptMillis = obj.long("lastAttempt"),
        )
    }

    /** The pause isn't kept: the next send finds out whether it still holds. */
    fun save(storage: SharingStorage, s: LocationSyncState) {
        val map = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        s.generation?.let { map["generation"] = kotlinx.serialization.json.JsonPrimitive(it) }
        s.placesDigest?.let { map["placesDigest"] = kotlinx.serialization.json.JsonPrimitive(it) }
        s.lastSentMillis?.let { map["lastSent"] = kotlinx.serialization.json.JsonPrimitive(it) }
        s.lastFixSentMillis?.let { map["lastFixSent"] = kotlinx.serialization.json.JsonPrimitive(it) }
        s.lastFixSource?.let { map["lastFixSource"] = kotlinx.serialization.json.JsonPrimitive(it.wire) }
        s.lastAttemptMillis?.let { map["lastAttempt"] = kotlinx.serialization.json.JsonPrimitive(it) }
        storage.putJson("location.sync", kotlinx.serialization.json.JsonObject(map))
    }
}

/** A hook the chat calls when a message is sent, set by [app.conduit.android.ConduitApp]. */
object LocationHooks {
    @Volatile var messageSent: (() -> Unit)? = null
    @Volatile var appOpened: (() -> Unit)? = null

    /** A Walking past geofence transition (spot id, entered, at millis), from [SpotGeofenceReceiver]. */
    @Volatile var spotTransition: ((String, Boolean, Long) -> Unit)? = null
}
