package app.conduit.android.push

import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.net.DashboardUrl
import app.conduit.android.proto.Parse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * A JSON request to the signed-in dashboard's plugin routes, over the same
 * REST client the app uses (iOS `dashboardRequest`, which every pairing and
 * key-provisioning call goes through).
 */
fun interface DashboardRequest {
    /**
     * @param path the route below the dashboard's base URL.
     * @param profile the profile the plugin should act for (`null` for the dashboard's own).
     * @param query extra query parameters; the caller adds `profile` itself.
     */
    suspend fun request(
        method: String,
        path: String,
        profile: String,
        query: List<Pair<String, String>>,
        body: JsonObject?,
    ): JsonObject
}

/**
 * The push pairing and transport service: resolves Direct Connection,
 * UnifiedPush, and FCM relay transports, manages pairing, gateway controls,
 * and end-to-end encryption key provisioning & rotation.
 *
 * Under [PushTransportPreference.AUTO] or [PushTransportPreference.DIRECT],
 * enabling notifications works immediately via Direct Connection without
 * demanding a Push Relay URL or Firebase.
 */
class PushService(
    private val store: PushStore,
    private val relay: RelayClient,
    private val tokens: MessagingToken,
    private val dashboard: DashboardRequest,
    private val deviceName: String,
    /** The signed-in dashboard's base URL, or null when signed out. */
    private val baseUrl: () -> String?,
    private val now: () -> Long = System::currentTimeMillis,
    /** Runs after a successful pairing; the app reports its presented screens then. */
    private val onPaired: suspend () -> Unit = {},
    /** UnifiedPush distributor discovery and REGISTER/UNREGISTER intent sender. */
    private val unifiedPush: UnifiedPushController = NoOpUnifiedPushController,
    /** Invoked whenever Direct Connection background/foreground polling should arm or disarm. */
    private val onDirectStateChanged: (Boolean) -> Unit = {},
    /** Invoked whenever the turn-progress notification setting toggles on or off. */
    private val onLiveTurnProgressChanged: (Boolean) -> Unit = {},
    /** Invoked by [sendLocalTestNotification] to post a real local Android notification. */
    private val onSendLocalTestNotification: () -> Boolean = { false },
    /** The signed-in profile roster when the connection can list it itself; null reads it over the dashboard. */
    private val listProfiles: (suspend () -> List<String>)? = null,
) : PushPairingClient {

    private val _relayUrl = MutableStateFlow(store.relayUrl)
    override val relayUrl: StateFlow<String> = _relayUrl.asStateFlow()

    private val _transportPreference = MutableStateFlow(store.transportPreference)
    override val transportPreference: StateFlow<PushTransportPreference> = _transportPreference.asStateFlow()

    private val _directEnabled = MutableStateFlow(store.directEnabled)
    override val directEnabled: StateFlow<Boolean> = _directEnabled.asStateFlow()

    private val _unifiedPushDistributor = MutableStateFlow(store.unifiedPushDistributor)
    override val unifiedPushDistributor: StateFlow<String?> = _unifiedPushDistributor.asStateFlow()

    private val _unifiedPushEndpoint = MutableStateFlow(store.unifiedPushEndpoint)
    override val unifiedPushEndpoint: StateFlow<String?> = _unifiedPushEndpoint.asStateFlow()

    private val _isRegistered = MutableStateFlow(computeIsRegistered())
    override val isRegistered: StateFlow<Boolean> = _isRegistered.asStateFlow()

    private val _activeTransportState = MutableStateFlow(resolveTransport())
    override val activeTransportState: StateFlow<ActivePushTransport> = _activeTransportState.asStateFlow()

    private val _detail = MutableStateFlow(initialDetail())
    override val detail: StateFlow<NotificationDetail> = _detail.asStateFlow()

    private val _e2eStatusState = MutableStateFlow(buildE2EStatus(isRotating = false))
    override val e2eStatusState: StateFlow<E2EStatusSnapshot> = _e2eStatusState.asStateFlow()

    private val _pairedGateways = MutableStateFlow<List<PairedGatewayInfo>>(emptyList())
    override val pairedGateways: StateFlow<List<PairedGatewayInfo>> = _pairedGateways.asStateFlow()

    private val _notificationPreferences = MutableStateFlow(store.notificationPreferences)
    override val notificationPreferences: StateFlow<NotificationPreferences> = _notificationPreferences.asStateFlow()

    private val _badgeMode = MutableStateFlow(store.badgeMode)
    override val badgeMode: StateFlow<NotificationBadgeMode> = _badgeMode.asStateFlow()

    private val _liveBackgroundEnabled = MutableStateFlow(store.liveBackgroundEnabled)
    override val liveBackgroundEnabled: StateFlow<Boolean> = _liveBackgroundEnabled.asStateFlow()

    private val _liveTurnProgressEnabled = MutableStateFlow(store.liveTurnProgressEnabled)
    override val liveTurnProgressEnabled: StateFlow<Boolean> = _liveTurnProgressEnabled.asStateFlow()

    private fun initialDetail(): NotificationDetail {
        val reg = store.registration
        return if (reg != null) detailOf(reg.preferences) else store.notificationDetail
    }

    private fun computeIsRegistered(): Boolean =
        store.registration != null ||
            store.directEnabled ||
            (store.notificationPreferences.enabled &&
                resolveTransport() == ActivePushTransport.UNIFIED_PUSH &&
                !store.unifiedPushEndpoint.isNullOrBlank())

    private fun resolveTransport(): ActivePushTransport = PushTransportResolver.resolve(
        preference = store.transportPreference,
        fcmAvailable = tokens.isAvailable(),
        hasRelayUrl = store.relayUrl.trim().isNotEmpty(),
        unifiedPushDistributorSelected = !store.unifiedPushDistributor.isNullOrBlank(),
    )

    private fun refreshResolvedState() {
        _activeTransportState.value = resolveTransport()
        _isRegistered.value = computeIsRegistered()
        _e2eStatusState.value = buildE2EStatus(isRotating = _e2eStatusState.value.isRotating)
    }

    override fun activeTransport(): ActivePushTransport = resolveTransport().also {
        _activeTransportState.value = it
    }

    override fun isFirebaseAvailable(): Boolean = tokens.isAvailable()

    override fun firebaseRuntimeConfig(): FirebaseRuntimeConfig? = store.firebaseRuntimeConfig

    override fun setFirebaseRuntimeConfig(config: FirebaseRuntimeConfig?): Boolean {
        if (config == null) {
            store.firebaseRuntimeConfig = null
            // Availability follows the stored config at once (see
            // FirebaseMessagingToken): clearing flips FCM back off in the
            // UI even though this process initialized a Firebase app from
            // the config while it was stored.
            refreshResolvedState()
            return true
        }
        val clean = config.normalized()
        if (!clean.isValid()) return false
        store.firebaseRuntimeConfig = clean
        // Resolving the transport asks the token whether Firebase is
        // available from the stored config (initializing nothing), so
        // FCM can become the active transport here.
        refreshResolvedState()
        return true
    }

    override suspend fun clearFirebaseRuntimeConfig(): Boolean {
        val wasArmed = store.registration != null || store.directEnabled
        try {
            // Retire the registration and forget the token while the
            // Firebase app from the stored config still exists: once the
            // config is cleared, the token can no longer be deleted.
            store.registration?.takeUnless { it.isUnifiedPush }?.let { retireRegistration(it) }
        } finally {
            // Even when retiring is cancelled mid-flight, the stored
            // config still goes: registration and config must never split.
            store.firebaseRuntimeConfig = null
            refreshResolvedState()
        }
        if (wasArmed) reconcileTransport()
        return true
    }

    /** Whether [DirectHostPushWatcher] and [DirectPushJobService] should actively poll the host. */
    fun shouldRunDirectWatcher(): Boolean = store.directEnabled

    override fun setTransportPreference(preference: PushTransportPreference) {
        store.transportPreference = preference
        _transportPreference.value = preference
        val resolved = resolveTransport()
        _activeTransportState.value = resolved
        if (_isRegistered.value) {
            if (resolved == ActivePushTransport.DIRECT && !store.directEnabled) {
                ensureNotificationsEnabledFlag()
                store.directEnabled = true
                _directEnabled.value = true
                onDirectStateChanged(true)
            } else if (resolved != ActivePushTransport.DIRECT && store.directEnabled && store.registration != null) {
                disarmDirectIfActive()
            }
        }
        _isRegistered.value = computeIsRegistered()
    }

    override fun setDirectEnabled(enabled: Boolean) {
        store.directEnabled = enabled
        if (enabled) ensureNotificationsEnabledFlag()
        _directEnabled.value = enabled
        onDirectStateChanged(enabled)
        if (!enabled) {
            store.directReplyCursors = emptyMap()
        }
        refreshResolvedState()
    }

    override fun setLiveBackgroundEnabled(enabled: Boolean) {
        store.liveBackgroundEnabled = enabled
        _liveBackgroundEnabled.value = enabled
        if (store.directEnabled) {
            onDirectStateChanged(true)
        }
    }

    override fun setLiveTurnProgressEnabled(enabled: Boolean) {
        store.liveTurnProgressEnabled = enabled
        _liveTurnProgressEnabled.value = enabled
        onLiveTurnProgressChanged(enabled)
    }

    override fun setBadgeMode(mode: NotificationBadgeMode) {
        store.badgeMode = mode
        _badgeMode.value = mode
    }

    override suspend fun setNotificationPreferences(preferences: NotificationPreferences) {
        val synced = preferences.withDetail(store.notificationDetail)
        store.notificationPreferences = synced
        _notificationPreferences.value = synced
        syncPreferencesToRelay { synced }
    }

    override fun availableUnifiedPushDistributors(): List<UnifiedPushDistributor> =
        unifiedPush.availableDistributors()

    override fun selectUnifiedPushDistributor(packageName: String?): Boolean {
        val trimmed = packageName?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmed == null) {
            unifiedPush.unregister()
            store.unifiedPushDistributor = null
            store.unifiedPushEndpoint = null
            store.unifiedPushToken = null
            _unifiedPushDistributor.value = null
            _unifiedPushEndpoint.value = null
            refreshResolvedState()
            return true
        }
        val ok = unifiedPush.register(trimmed)
        if (ok) {
            store.unifiedPushDistributor = trimmed
            _unifiedPushDistributor.value = trimmed
            _unifiedPushEndpoint.value = store.unifiedPushEndpoint
            refreshResolvedState()
        }
        return ok
    }

    override fun sendLocalTestNotification(): Boolean = onSendLocalTestNotification()

    override fun e2eStatus(): E2EStatusSnapshot = buildE2EStatus(isRotating = _e2eStatusState.value.isRotating).also {
        _e2eStatusState.value = it
    }

    override fun pairedGatewaysSnapshot(): List<PairedGatewayInfo> = _pairedGateways.value

    override suspend fun setDetail(detail: NotificationDetail) {
        store.notificationDetail = detail
        _detail.value = detail
        val updatedLocalPrefs = store.notificationPreferences.withDetail(detail)
        store.notificationPreferences = updatedLocalPrefs
        _notificationPreferences.value = updatedLocalPrefs
        syncPreferencesToRelay { it.withDetail(detail) }
    }

    private suspend fun syncPreferencesToRelay(change: (NotificationPreferences) -> NotificationPreferences) {
        fun changed() = store.registration?.let { it.copy(preferences = change(it.preferences)) }
        // This phone draws the push, so the choice holds even if the relay can't be told now:
        // the next enable() sends it again.
        store.registration = changed() ?: return
        fcmTokenLock.withLock {
            // Again, because a token sent meanwhile stored the preferences it started with.
            val updated = changed() ?: return
            store.registration = updated
            updated.deviceToken?.let { tokenOrEndpoint ->
                if (isUnifiedPushToken(tokenOrEndpoint)) {
                    updateUnifiedPushRelay(updated, tokenOrEndpoint)
                } else {
                    update(updated, tokenOrEndpoint)
                }
            }
        }
    }

    private fun isUnifiedPushToken(token: String): Boolean =
        token.startsWith("https://", ignoreCase = true) || token.startsWith("http://", ignoreCase = true)

    private val RelayRegistration.isUnifiedPush: Boolean
        get() = deviceToken?.let(::isUnifiedPushToken) == true

    private fun ensureNotificationsEnabledFlag() {
        val current = store.notificationPreferences
        if (!current.enabled) {
            val reEnabled = current.copy(enabled = true)
            store.notificationPreferences = reEnabled
            _notificationPreferences.value = reEnabled
        }
    }

    private fun detailOf(preferences: NotificationPreferences) = when {
        preferences.showPreviews -> NotificationDetail.Previews
        preferences.showChatNames -> NotificationDetail.ChatNames
        else -> NotificationDetail.Generic
    }

    override fun setRelayUrl(url: String) {
        val trimmed = url.trim().trimEnd('/')
        store.relayUrl = trimmed
        _relayUrl.value = trimmed
        refreshResolvedState()
    }

    /**
     * Turns notifications on using the resolved transport:
     * - Under `DIRECT` (or `AUTO` without Firebase+relay / UnifiedPush): activates Direct Connection
     *   immediately without requiring a Push Relay URL or Firebase.
     * - Under `UNIFIED_PUSH`: registers with the selected distributor (and with the push relay if a
     *   relay URL and endpoint are available).
     * - Under `FCM`: gets this phone's FCM token and registers/updates at the configured push relay.
     */
    override suspend fun enable() {
        ensureNotificationsEnabledFlag()
        when (activeTransport()) {
            ActivePushTransport.DIRECT -> {
                store.directEnabled = true
                _directEnabled.value = true
                onDirectStateChanged(true)
                refreshResolvedState()
            }
            ActivePushTransport.UNIFIED_PUSH -> {
                enableUnifiedPush()
            }
            ActivePushTransport.FCM -> {
                enableFcmRelay()
            }
        }
    }

    /**
     * Brings the armed transport in line with the resolved one after a
     * synchronous setter flipped the resolution: registers with FCM,
     * arms Direct, or joins UnifiedPush, retiring whatever the flip
     * stranded. A no-op while nothing is armed yet.
     */
    override suspend fun reconcileActiveTransport() {
        // Armed means a registration exists or Direct is on. The plain
        // enabled preference cannot gate this: it defaults to true, so a
        // never-enabled phone would arm itself here.
        if (store.registration == null && !store.directEnabled) return
        reconcileTransport()
    }

    private suspend fun reconcileTransport() {
        val configured = store.relayUrl.trim().trimEnd('/')
        val registration = store.registration
        when (resolveTransport()) {
            ActivePushTransport.FCM -> when {
                // Also when already registered there: other Firebase settings
                // mean another token.
                tokens.isAvailable() && configured.isNotEmpty() -> enableFcmRelay()

                else -> {
                    // FCM is resolved but cannot be used: retire a stranded
                    // registration (any of them when no relay is configured)
                    // and stop claiming Direct delivery under the FCM label.
                    if (registration != null && (configured.isEmpty() || !registration.isUnifiedPush)) {
                        retireRegistration(registration)
                    }
                    disarmDirectIfActive()
                    refreshResolvedState()
                }
            }

            ActivePushTransport.DIRECT -> {
                if (configured.isEmpty() && registration != null) {
                    // With no relay configured, the old registration is
                    // stale. One kept under DIRECT while a relay is still
                    // set stays for tokenRefreshed, as before.
                    retireRegistration(registration)
                }
                if (!store.directEnabled) {
                    ensureNotificationsEnabledFlag()
                    store.directEnabled = true
                    _directEnabled.value = true
                    onDirectStateChanged(true)
                }
                refreshResolvedState()
            }

            ActivePushTransport.UNIFIED_PUSH -> enableUnifiedPush()
        }
    }

    /**
     * Held while an FCM token is sent to the relay. Firebase reports a new
     * token to [tokenRefreshed] while [enableFcmRelay] is still asking for it,
     * and only one of them at a time can wait for the relay's proof
     * ([TokenProofChallenges]).
     */
    private val fcmTokenLock = Mutex()

    private suspend fun enableFcmRelay() {
        val configured = store.relayUrl.trim().trimEnd('/')
        if (configured.isEmpty()) throw PushException(tr("Set the push relay's address first."))
        fcmTokenLock.withLock { registerOrUpdateFcmRelay(configured, tokens.token()) }
        disarmDirectIfActive()
        refreshResolvedState()
    }

    private suspend fun registerOrUpdateFcmRelay(relayUrl: String, token: String) {
        val existing = store.registration
        val syncedPrefs = store.notificationPreferences.withDetail(store.notificationDetail).copy(enabled = true)
        if (existing != null && existing.relayUrl == relayUrl && !existing.isUnifiedPush) {
            update(existing.copy(preferences = syncedPrefs), token)
            return
        }
        // Registering at another relay, or the first time: the previous
        // registration is this phone's too, so it is retired rather than left
        // pushing to a token nobody reads.
        if (existing != null) {
            try {
                relay.delete(existing.relayUrl, existing.installationId, existing.credential)
            } catch (_: PushException) {
                // A relay that already forgot it (or can't be reached) has
                // nothing left to remove that this phone needs.
            }
        }
        register(relayUrl, token, syncedPrefs)
    }

    private suspend fun enableUnifiedPush() {
        val distributor = store.unifiedPushDistributor?.takeIf { it.isNotBlank() }
            ?: throw PushException(tr("Choose a UnifiedPush distributor first."))
        val existingEndpoint = store.unifiedPushEndpoint?.takeIf { it.isNotBlank() }
        if (existingEndpoint == null) {
            val sent = unifiedPush.register(distributor)
            if (!sent) throw PushException(tr("Couldn't register with the UnifiedPush distributor."))
        }
        val endpoint = store.unifiedPushEndpoint?.takeIf { it.isNotBlank() }
        val configured = store.relayUrl.trim().trimEnd('/')
        if (endpoint != null && configured.isNotEmpty()) {
            registerOrUpdateUnifiedPushRelay(configured, endpoint)
            disarmDirectIfActive()
        } else {
            // Keep Direct Connection active until both a UnifiedPush endpoint AND a
            // relay URL are ready so the user never ends up with zero delivery.
            if (!store.directEnabled) {
                store.directEnabled = true
                _directEnabled.value = true
                onDirectStateChanged(true)
            }
        }
        refreshResolvedState()
    }

    private suspend fun registerOrUpdateUnifiedPushRelay(relayUrl: String, endpoint: String) {
        val existing = store.registration
        val syncedPrefs = store.notificationPreferences.withDetail(store.notificationDetail).copy(enabled = true)
        if (existing != null && existing.relayUrl == relayUrl) {
            updateUnifiedPushRelay(existing.copy(preferences = syncedPrefs), endpoint)
            return
        }
        if (existing != null) {
            try {
                relay.delete(existing.relayUrl, existing.installationId, existing.credential)
            } catch (_: PushException) {
            }
        }
        val webPushKeys = WebPushCrypto.ensureKeys(store).publicKeys()
        val created = relay.registerEndpoint(relayUrl, endpoint, syncedPrefs, webPushKeys = webPushKeys)
        store.registration = RelayRegistration(
            relayUrl = relayUrl,
            installationId = created.installationId,
            credential = created.credential,
            deviceToken = endpoint,
            preferences = syncedPrefs,
        )
    }

    private suspend fun updateUnifiedPushRelay(registration: RelayRegistration, endpoint: String) {
        val webPushKeys = WebPushCrypto.ensureKeys(store).publicKeys()
        if (relay.updateEndpoint(
                registration.relayUrl,
                registration.installationId,
                registration.credential,
                endpoint,
                registration.preferences,
                webPushKeys = webPushKeys,
            )
        ) {
            store.registration = registration.copy(deviceToken = endpoint)
            return
        }
        store.registration = null
        val created = relay.registerEndpoint(registration.relayUrl, endpoint, registration.preferences, webPushKeys = webPushKeys)
        store.registration = RelayRegistration(
            relayUrl = registration.relayUrl,
            installationId = created.installationId,
            credential = created.credential,
            deviceToken = endpoint,
            preferences = registration.preferences,
        )
    }

    /** Forgets [registration] locally, then removes it at the relay and, when asked, forgets the FCM token. */
    private suspend fun retireRegistration(
        registration: RelayRegistration,
        deleteToken: Boolean = !registration.isUnifiedPush,
    ) {
        store.registration = null
        try {
            relay.delete(registration.relayUrl, registration.installationId, registration.credential)
        } catch (_: PushException) {
            // The registration is gone locally either way; see disable().
        }
        if (deleteToken) {
            try {
                tokens.delete()
            } catch (_: PushException) {
                // Same.
            }
        }
    }

    private fun disarmDirectIfActive() {
        if (store.directEnabled) {
            store.directEnabled = false
            _directEnabled.value = false
            onDirectStateChanged(false)
            store.directReplyCursors = emptyMap()
        }
    }

    /** Turns notifications off: disarms Direct Connection, unregisters UnifiedPush, removes any relay registration and forgets the FCM token. */
    override suspend fun disable() {
        val existing = store.registration
        store.registration = null
        val disabledPrefs = store.notificationPreferences.copy(enabled = false)
        store.notificationPreferences = disabledPrefs
        _notificationPreferences.value = disabledPrefs
        val hadDirect = store.directEnabled
        store.directEnabled = false
        _directEnabled.value = false
        if (hadDirect) {
            onDirectStateChanged(false)
        }
        store.directReplyCursors = emptyMap()
        if (!store.unifiedPushEndpoint.isNullOrBlank() || !store.unifiedPushToken.isNullOrBlank()) {
            unifiedPush.unregister()
            store.unifiedPushEndpoint = null
            store.unifiedPushToken = null
            _unifiedPushEndpoint.value = null
        }
        _isRegistered.value = false
        if (existing != null) {
            try {
                relay.delete(existing.relayUrl, existing.installationId, existing.credential)
            } catch (_: PushException) {
                // The token goes next, which makes the relay's registration
                // inert either way; a failure here must not keep
                // notifications on for the person who turned them off.
            }
            try {
                tokens.delete()
            } catch (_: PushException) {
                // Same.
            }
        }
        refreshResolvedState()
    }

    /**
     * The plugin's `GET /e2e` for [profile], answered for this phone, and the
     * key work it implies: a pairing that needs a key gets one, and one the
     * host asks to rotate gets a new one.
     */
    override suspend fun status(profile: String): PairingStatus {
        val registration = store.registration
        val status = try {
            readStatus(profile, registration)
        } catch (e: PushException) {
            // In Direct Connection mode without a relay registration, an older host without
            // the conduit_push plugin degrades cleanly instead of failing the screen.
            val httpCause = e.cause as? DashboardHttpException
            if (registration == null && store.directEnabled && httpCause?.status in UNSUPPORTED_HTTP_STATUSES) {
                _pairedGateways.value = emptyList()
                return PairingStatus(ProfilePairing.Unpaired)
            }
            throw e
        }
        if (!status.boolean("paired")) {
            _pairedGateways.value = emptyList()
            store.isMainGateway = false
            return PairingStatus(ProfilePairing.Unpaired)
        }
        val ours = registration != null && status.string("installation_id") == registration.installationId
        val devices = devices(status)
        updateGatewaySnapshot(status, devices, registration?.installationId)
        if (ours) {
            rememberListedGateways(status)
            provisionKeyIfNeeded(profile, registration, status)
        }
        _e2eStatusState.value = buildE2EStatus(isRotating = false)
        return PairingStatus(
            pairing = if (ours) ProfilePairing.ThisDevice else ProfilePairing.OtherDevice,
            devices = devices,
        )
    }

    /**
     * Pairs [profile] with this phone and gives the pairing an encryption key.
     *
     * With a relay registration this claims a code the relay minted for this
     * phone and hands it to the host, which saves it as the profile's
     * `conduit-push.json` — the file the host's calls status reads as paired.
     *
     * Under Direct Connection (no relay registration, under `AUTO` or
     * `DIRECT`) there is no code to claim and nothing is written host-side:
     * pairing arms Direct polling globally, which is app-local state (the
     * watcher then polls every profile on the signed-in host). Calls settings
     * therefore treat Direct-armed as paired alongside the host's own paired flag.
     */
    override suspend fun pair(profile: String) {
        val registration = store.registration
        if (registration == null) {
            // Direct Connection (and the "notifications off yet" refusal):
            // there is nothing host-side to pair, so one profile is all there is.
            pairOne(profile)
            return
        }
        // A relay pairing is per gateway, so every bot needs its own. Pair the
        // profile being viewed first (its result decides whether the rest are
        // worth trying), then the rest of the roster, keeping the failures
        // instead of letting one bot abort the others.
        pairOne(profile)
        val others = profileNamesForPairing(profile)
        val failed = mutableListOf<String>()
        var paired = 1
        for (other in others) {
            try {
                pairOne(other, updateSnapshot = false)
                paired++
            } catch (e: CancellationException) {
                throw e
            } catch (e: PushException) {
                failed += other
            }
        }
        if (failed.isNotEmpty()) {
            throw PushException(
                trf(
                    "Paired %s of %s bots. Failed: %s",
                    paired.toString(),
                    (paired + failed.size).toString(),
                    failed.joinToString(", "),
                ),
            )
        }
    }

    /**
     * Profiles to pair besides [profile]: the connected roster
     * ([listProfiles]) first, then `GET /api/profiles`, then Kanban's,
     * degrading on 404/405/501 (older single-profile host) and throwing on
     * any other failure — [pair] already paired [profile], so a silent
     * empty roster would pass off one bot paired as every bot paired.
     * A provider answer naming only [profile] is trusted (single-profile
     * host); only an empty or failed read falls through to HTTP.
     */
    private suspend fun profileNamesForPairing(profile: String): List<String> {
        val listed = try {
            listProfiles?.invoke().orEmpty().filter { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
        val names = listed.ifEmpty {
            listOf(PROFILES_PATH, KANBAN_PROFILES_PATH).firstNotNullOfOrNull { path ->
                try {
                    val res = dashboardCall("GET", path, profile, emptyList(), null)
                    Parse.profiles((res["_array"] as? JsonArray) ?: res)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    val http = generateSequence(e) { it.cause }
                        .filterIsInstance<DashboardHttpException>().firstOrNull()
                    if (http?.status in UNSUPPORTED_HTTP_STATUSES) null
                    else throw PushException(
                        trf("Paired %s, but couldn't load the other bots.", profile), e,
                    )
                }
            }.orEmpty()
        }
        return names.filter { it.isNotBlank() && it != profile }.distinct()
    }

    private suspend fun pairOne(profile: String, updateSnapshot: Boolean = true) {
        val registration = store.registration
        if (registration == null) {
            if (activeTransport() == ActivePushTransport.DIRECT) {
                baseUrl()?.takeIf { it.isNotBlank() }
                    ?: throw PushException(tr("Sign in to your dashboard before pairing."))
                ensureNotificationsEnabledFlag()
                store.directEnabled = true
                _directEnabled.value = true
                onDirectStateChanged(true)
                refreshResolvedState()
                onPaired()
                return
            }
            throw PushException(tr("Turn on notifications on this device before pairing."))
        }
        val base = baseUrl()?.takeIf { it.isNotBlank() }
            ?: throw PushException(tr("Sign in to your dashboard before pairing."))
        val dashboardId = store.dashboardId(normalizedDashboard(base)) { UUID.randomUUID().toString() }
        val pairing = relay.createPairing(
            relayUrl = registration.relayUrl,
            installationId = registration.installationId,
            credential = registration.credential,
            dashboardId = dashboardId,
        )
        val body = buildJsonObject {
            put("pairing_code", pairing.code)
            put("relay_url", registration.relayUrl)
            put("also", true)
            put("auto", false)
            put("installation_id", registration.installationId)
            put("device_name", deviceName)
        }
        val response = dashboardCall("POST", PAIR_PATH, profile, emptyList(), body)
        if (!response.boolean("ok") || response.string("installation_id") != registration.installationId) {
            throw PushException(tr("The plugin didn't confirm the pairing."))
        }
        val gatewayId = response.string("gateway_id")
            ?: throw PushException(tr("The plugin didn't say which pairing it made."))
        if (updateSnapshot && response["main"] is JsonPrimitive) {
            store.isMainGateway = response.boolean("main")
        }
        // The pairing is made; the key it seals with comes next, from the
        // pairing's own answer so it can't be another device's.
        val latestStatus = readStatus(profile, registration)
        provisionKeyIfNeeded(profile, registration, latestStatus, gatewayId)
        if (updateSnapshot) {
            updateGatewaySnapshot(latestStatus, devices(latestStatus), registration.installationId)
        }
        _e2eStatusState.value = buildE2EStatus(isRotating = false)
        onPaired()
    }

    /**
     * A registration-proof nonce the relay pushed to this phone
     * ([ConduitMessagingService] routes challenge pushes here): it completes
     * the registration or token change waiting on it in [RelayClient].
     */
    fun onTokenChallenge(nonce: String): Boolean = relay.onTokenChallenge(nonce)

    /**
     * Rotates the E2E notification encryption key for [profile] via
     * `POST /api/plugins/conduit_push/e2e/rotate`, degrading gracefully to the
     * v1 `POST /api/plugins/conduit_push/e2e` handover or returning `false` if
     * an older plugin returns 404/405/501.
     */
    override suspend fun rotateE2EKey(profile: String): Boolean {
        val registration = store.registration
        val records = pruneExpiredKeys()
        val installationId = registration?.installationId
            ?: records.firstOrNull { it.retiredAt == null }?.installationId
            ?: throw PushException(tr("Pair this device before rotating encryption keys."))

        val existingCurrent = records
            .filter { it.installationId == installationId && it.retiredAt == null }
            .maxByOrNull { it.createdAt }

        val gatewayId = existingCurrent?.gatewayId
            ?: _pairedGateways.value.firstOrNull { it.installationId == installationId }?.gatewayId
            ?: try {
                val st = readStatus(profile, registration)
                st.string("gateway_id")
            } catch (e: PushException) {
                val httpCause = e.cause as? DashboardHttpException
                if (httpCause?.status in UNSUPPORTED_HTTP_STATUSES) return false
                throw e
            }
            ?: throw PushException(tr("No paired gateway found for this profile."))

        _e2eStatusState.value = buildE2EStatus(isRotating = true)
        return try {
            val dashboardId = baseUrl()?.takeIf { it.isNotBlank() }?.let { base ->
                store.dashboardId(normalizedDashboard(base)) { UUID.randomUUID().toString() }
            }
            val fresh = NotificationE2E.newRecord(
                installationId = installationId,
                gatewayId = gatewayId,
                dashboardId = dashboardId,
                profile = profile,
                now = now(),
            )
            val rotateBody = buildJsonObject {
                put("installation_id", fresh.installationId)
                put("gateway_id", fresh.gatewayId)
                put("kid", fresh.kid)
                put("secret", NotificationE2E.base64Url(fresh.secret))
                existingCurrent?.kid?.let { put("previous_kid", it) }
            }
            val rotated = try {
                val response = dashboard.request("POST", E2E_ROTATE_PATH, profile, emptyList(), rotateBody)
                response["ok"] != JsonPrimitive(false)
            } catch (e: DashboardHttpException) {
                if (e.status in UNSUPPORTED_HTTP_STATUSES) {
                    fallbackRotateViaHandover(profile, fresh)
                } else {
                    throw PushException(e.userMessage, e)
                }
            }
            if (rotated) {
                commitNewKey(fresh)
                store.e2eRotatedAtMs = now()
            }
            rotated
        } finally {
            _e2eStatusState.value = buildE2EStatus(isRotating = false)
        }
    }

    private suspend fun fallbackRotateViaHandover(profile: String, fresh: NotificationE2E.KeyRecord): Boolean {
        val body = buildJsonObject {
            put("installation_id", fresh.installationId)
            put("gateway_id", fresh.gatewayId)
            put("kid", fresh.kid)
            put("secret", NotificationE2E.base64Url(fresh.secret))
        }
        return try {
            val response = dashboard.request("POST", E2E_PATH, profile, emptyList(), body)
            response.boolean("ok") && response.string("kid") == fresh.kid
        } catch (e: DashboardHttpException) {
            if (e.status in UNSUPPORTED_HTTP_STATUSES) false else throw PushException(e.userMessage, e)
        }
    }

    /**
     * Marks [gatewayId] as the main gateway for [profile] via
     * `POST /api/plugins/conduit_push/pair/main`. Degrades cleanly to `false`
     * if an older plugin returns 404/405/501.
     */
    override suspend fun setMainGateway(profile: String, gatewayId: String, installationId: String?): Boolean {
        val targetInstall = installationId
            ?: _pairedGateways.value.firstOrNull { it.gatewayId == gatewayId }?.installationId
            ?: store.registration?.installationId
        val body = buildJsonObject {
            put("gateway_id", gatewayId)
            targetInstall?.let { put("installation_id", it) }
        }
        val response = try {
            dashboard.request("POST", PAIR_MAIN_PATH, profile, emptyList(), body)
        } catch (e: DashboardHttpException) {
            if (e.status in UNSUPPORTED_HTTP_STATUSES) return false
            throw PushException(e.userMessage, e)
        }
        if (response["ok"] == JsonPrimitive(false)) return false
        val ownInstall = store.registration?.installationId
        if (ownInstall != null && targetInstall != null) {
            store.isMainGateway = (targetInstall == ownInstall)
        } else {
            store.isMainGateway = true
        }
        _pairedGateways.value = _pairedGateways.value.map { gw ->
            gw.copy(isMain = gw.gatewayId == gatewayId)
        }
        return true
    }

    /**
     * Removes [gatewayId] from [profile] via
     * `POST /api/plugins/conduit_push/pair/remove`. Degrades cleanly to `false`
     * if an older plugin returns 404/405/501.
     */
    override suspend fun removePairing(profile: String, gatewayId: String, installationId: String?): Boolean {
        val targetInstall = installationId
            ?: _pairedGateways.value.firstOrNull { it.gatewayId == gatewayId }?.installationId
            ?: store.registration?.installationId
        val body = buildJsonObject {
            put("gateway_id", gatewayId)
            targetInstall?.let { put("installation_id", it) }
        }
        val response = try {
            dashboard.request("POST", PAIR_REMOVE_PATH, profile, emptyList(), body)
        } catch (e: DashboardHttpException) {
            if (e.status in UNSUPPORTED_HTTP_STATUSES) return false
            throw PushException(e.userMessage, e)
        }
        if (response["ok"] == JsonPrimitive(false)) return false

        val reg = store.registration
        if (reg != null && (targetInstall == null || targetInstall == reg.installationId)) {
            try {
                relay.deleteGateway(reg.relayUrl, reg.installationId, reg.credential, gatewayId)
            } catch (_: PushException) {
                // Host already removed the pairing; best-effort relay cleanup must not fail removal.
            }
            for (record in store.keyRecords()) {
                if (record.gatewayId == gatewayId) {
                    store.removeKey(record.kid)
                }
            }
            store.isMainGateway = false
        }
        _pairedGateways.value = _pairedGateways.value.filterNot { it.gatewayId == gatewayId }
        _e2eStatusState.value = buildE2EStatus(isRotating = false)
        return true
    }

    /**
     * Queries `GET /api/plugins/conduit_push/waiting` for [profile], degrading
     * cleanly to `WaitingSnapshot(0, 0, supported = false)` if an older plugin
     * returns 404/405/501.
     */
    override suspend fun fetchWaiting(profile: String): WaitingSnapshot {
        val response = try {
            dashboard.request("GET", WAITING_PATH, profile, emptyList(), null)
        } catch (e: DashboardHttpException) {
            if (e.status in UNSUPPORTED_HTTP_STATUSES) {
                return WaitingSnapshot(waitingCount = 0, questionsCount = 0, supported = false)
            }
            throw PushException(e.userMessage, e)
        }
        val waitingCount = (response["waiting"] as? JsonArray)?.size ?: 0
        val questionsCount = (response["questions"] as? JsonArray)?.count { element ->
            val obj = element as? JsonObject ?: return@count false
            val status = obj.string("status")
            status == null || status == "open"
        } ?: 0
        return WaitingSnapshot(
            waitingCount = waitingCount,
            questionsCount = questionsCount,
            supported = true,
            raw = response,
        )
    }

    /**
     * Called by [UnifiedPushReceiver] when the distributor delivers a new
     * endpoint URL. Persists the endpoint and registers/updates it with the
     * configured push relay when one is set.
     */
    suspend fun onUnifiedPushEndpoint(endpoint: String) {
        val valid = UnifiedPushProtocol.validateEndpoint(endpoint) ?: return
        // Always record the distributor-issued endpoint (UnifiedPushReceiver already authenticated
        // the connector token), so picking a distributor while notifications are off populates the UI;
        // only register with the relay once notifications are enabled.
        store.unifiedPushEndpoint = valid
        _unifiedPushEndpoint.value = valid
        val configured = store.relayUrl.trim().trimEnd('/')
        if (store.notificationPreferences.enabled && configured.isNotEmpty() && activeTransport() == ActivePushTransport.UNIFIED_PUSH) {
            registerOrUpdateUnifiedPushRelay(configured, valid)
            disarmDirectIfActive()
        }
        refreshResolvedState()
    }

    /** Called by [UnifiedPushReceiver] when the distributor unregisters this app. */
    fun onUnifiedPushUnregistered() {
        store.unifiedPushEndpoint = null
        store.unifiedPushToken = null
        _unifiedPushEndpoint.value = null
        refreshResolvedState()
    }

    /** Clears a pending UnifiedPush token on pre-endpoint registration failure (AND_3.0.0). */
    fun onUnifiedPushRegistrationFailed(@Suppress("UNUSED_PARAMETER") reason: String?) {
        if (!store.unifiedPushEndpoint.isNullOrBlank()) return
        store.unifiedPushToken = null
        refreshResolvedState()
    }

    /**
     * A push token that changed ([ConduitMessagingService.onNewToken]): the
     * relay is told, since its old one no longer reaches this phone.
     */
    suspend fun tokenRefreshed(token: String) {
        // Before the wait: afterwards this can be the token Settings has just replaced.
        if (store.registration?.deviceToken == token) return
        fcmTokenLock.withLock { sendRefreshedToken(token) }
    }

    private suspend fun sendRefreshedToken(token: String) {
        // Whatever the preferred transport, a retained relay registration stays
        // worth keeping current: Direct arms app-local polling without
        // disarming the FCM listener (ConduitMessagingService has no transport
        // gate), so a token rotation while DIRECT is preferred would otherwise
        // strand the registration on a stale token and relay calls would go
        // nowhere. The UnifiedPush guard below still keeps a distributor
        // endpoint registration from being overwritten by an FCM token.
        val registration = store.registration ?: return
        if (registration.deviceToken?.let(::isUnifiedPushToken) == true) return
        if (registration.deviceToken == token) return
        if (relay.update(registration.relayUrl, registration.installationId, registration.credential, token, registration.preferences)) {
            store.registration = registration.copy(deviceToken = token)
        } else {
            // The relay no longer knows this installation: nothing to update,
            // and turning notifications on again registers afresh.
            store.registration = null
            refreshResolvedState()
        }
    }

    /**
     * Retries a token change whose relay update failed (see
     * [ConduitMessagingService.onNewToken]): when this phone's current token
     * no longer matches the registration, [tokenRefreshed] sends it again.
     */
    suspend fun reconcileFcmToken() {
        val registration = store.registration ?: return
        if (registration.deviceToken?.let(::isUnifiedPushToken) == true) return
        if (!tokens.isAvailable()) return
        tokenRefreshed(tokens.token())
    }

    /**
     * The relay id of the dashboard signed in now (the same normalized-URL
     * mapping [pair] stamps a pairing with), or null when signed out. A push
     * naming another dashboard is not this phone's to answer from its
     * notification (iOS fails closed the same way).
     */
    fun signedInDashboardId(): String? = baseUrl()?.takeIf { it.isNotBlank() }?.let(::dashboardIdOf)

    /** The id this phone's notifications know the dashboard at [baseUrl] by. */
    fun dashboardIdOf(baseUrl: String): String =
        store.dashboardId(normalizedDashboard(baseUrl)) { UUID.randomUUID().toString() }

    private suspend fun register(relayUrl: String, token: String, preferences: NotificationPreferences) {
        val created = relay.register(relayUrl, token, preferences)
        store.registration = RelayRegistration(
            relayUrl = relayUrl,
            installationId = created.installationId,
            credential = created.credential,
            deviceToken = token,
            preferences = preferences,
        )
    }

    /** Sends this registration's current token and preferences, remaking it when the relay forgot it. */
    private suspend fun update(registration: RelayRegistration, token: String) {
        if (relay.update(registration.relayUrl, registration.installationId, registration.credential, token, registration.preferences)) {
            store.registration = registration.copy(deviceToken = token)
            return
        }
        store.registration = null
        try {
            register(registration.relayUrl, token, registration.preferences)
        } finally {
            refreshResolvedState()
        }
    }

    private suspend fun readStatus(profile: String, registration: RelayRegistration?): JsonObject {
        val query = registration?.let { listOf("installation_id" to it.installationId) } ?: emptyList()
        return dashboardCall("GET", E2E_PATH, profile, query, null)
    }

    private suspend fun dashboardCall(
        method: String,
        path: String,
        profile: String,
        query: List<Pair<String, String>>,
        body: JsonObject?,
    ): JsonObject = try {
        dashboard.request(method, path, profile, query, body)
    } catch (e: DashboardHttpException) {
        throw PushException(e.userMessage, e)
    }

    /**
     * Keys a pairing that needs one, the Android port of iOS
     * `provisionEncryption` for one profile: a pairing the host already seals
     * with a key this phone holds is left alone (unless the host asks to
     * rotate), and one whose key the host lacks, or holds a key this phone
     * doesn't, gets a new key.
     *
     * @param gatewayId the pairing the key is for, when the caller just made
     *   it; otherwise the status names it.
     */
    private suspend fun provisionKeyIfNeeded(
        profile: String,
        registration: RelayRegistration,
        status: JsonObject,
        gatewayId: String? = null,
    ) {
        if (!status.boolean("paired")) return
        // A host without the crypto package can't seal anything: pairing still
        // works, its pushes just come in plaintext.
        if (status["crypto"] is JsonPrimitive && status.boolean("crypto") == false) return
        if (status.string("installation_id") != registration.installationId) return
        val pairingId = gatewayId ?: status.string("gateway_id")?.takeIf { it.isNotEmpty() } ?: return
        val records = pruneExpiredKeys()
        val held = NotificationE2E.currentRecord(pairingId, registration.installationId, records)
        val hostKid = (status["e2e"] as? JsonObject)?.string("kid")
        val hostHasOurKey = hostKid != null && records.any {
            it.kid == hostKid && it.gatewayId == pairingId && it.installationId == registration.installationId
        }
        if (hostHasOurKey) {
            // The host asks for a new key (its own rotation, or the key's age).
            if (status.boolean("rotate") && held != null) {
                provisionKey(profile, registration, pairingId)
                store.e2eRotatedAtMs = now()
            }
            return
        }
        provisionKey(profile, registration, pairingId)
    }

    /**
     * A new key handed over the dashboard connection, saved only once the host
     * confirms it took that key: an unconfirmed key is never relied on. The
     * key it replaces is kept for the grace period, as the host keeps it.
     */
    private suspend fun provisionKey(profile: String, registration: RelayRegistration, gatewayId: String) {
        val dashboardId = baseUrl()?.takeIf { it.isNotBlank() }?.let { base ->
            store.dashboardId(normalizedDashboard(base)) { UUID.randomUUID().toString() }
        }
        val record = NotificationE2E.newRecord(
            installationId = registration.installationId,
            gatewayId = gatewayId,
            dashboardId = dashboardId,
            profile = profile,
            now = now(),
        )
        val body = buildJsonObject {
            put("installation_id", record.installationId)
            put("gateway_id", record.gatewayId)
            put("kid", record.kid)
            put("secret", NotificationE2E.base64Url(record.secret))
        }
        val response = dashboardCall("POST", E2E_PATH, profile, emptyList(), body)
        if (!response.boolean("ok") || response.string("kid") != record.kid) {
            throw PushException(tr("The dashboard didn't take this phone's encryption key."))
        }
        commitNewKey(record)
    }

    private fun commitNewKey(record: NotificationE2E.KeyRecord) {
        // The marker goes down before the key, so no stored key ever exists
        // without it: a key that can't be read then fails closed.
        store.keysProvisioned = true
        store.saveKey(record)
        for (stale in store.keyRecords()) {
            if (stale.installationId == record.installationId && stale.gatewayId == record.gatewayId &&
                stale.kid != record.kid && stale.retiredAt == null
            ) {
                store.saveKey(stale.retired(now()))
            }
        }
    }

    /** Drops replaced keys past their grace period, which nothing opens with anymore. */
    private fun pruneExpiredKeys(): List<NotificationE2E.KeyRecord> {
        val records = store.keyRecords()
        val expired = NotificationE2E.expiredRecords(records, now())
        for (record in expired) store.removeKey(record.kid)
        return records.filterNot { expired.any { stale -> stale.kid == it.kid } }
    }

    private fun buildE2EStatus(isRotating: Boolean): E2EStatusSnapshot {
        val active = store.keyRecords().filter { it.retiredAt == null }
        val newest = active.maxByOrNull { it.createdAt }
        return E2EStatusSnapshot(
            hasKeys = active.isNotEmpty(),
            activeKeyCount = active.size,
            currentKid = newest?.kid,
            currentKeyCreatedAtMs = newest?.createdAt,
            lastRotatedAtMs = store.e2eRotatedAtMs,
            isRotating = isRotating,
        )
    }

    private fun updateGatewaySnapshot(
        status: JsonObject,
        devices: List<PairedDevice>,
        ownInstallationId: String?,
    ) {
        val fallbackGatewayId = status.string("gateway_id")
        val list = devices.mapNotNull { device ->
            val gwId = device.gatewayId
                ?: fallbackGatewayId?.takeIf { device.installationId == ownInstallationId || devices.size == 1 }
                ?: return@mapNotNull null
            PairedGatewayInfo(
                gatewayId = gwId,
                installationId = device.installationId,
                deviceName = device.name,
                isMain = device.isMain,
                relayRejected = device.relayRejected,
                isThisDevice = ownInstallationId != null && device.installationId == ownInstallationId,
            )
        }
        _pairedGateways.value = list
        if (ownInstallationId != null) {
            list.firstOrNull { it.isThisDevice }?.let { store.isMainGateway = it.isMain }
        }
    }

    /**
     * Keeps the pairings plaintext may still be trusted from, as the relay
     * lists them. Before the first key that's the whole list; after it, only
     * what it already named, so a pairing first listed once encryption is on
     * never joins (iOS `knownGatewayIDs`).
     */
    private fun rememberListedGateways(status: JsonObject) {
        // A push carries its pairing's relay gateway id, so those are the
        // entries the trust rule reads.
        val listed = buildSet {
            status.string("gateway_id")?.takeIf { it.isNotEmpty() }?.let { add(it) }
            (status["devices"] as? JsonArray)?.forEach { entry ->
                ((entry as? JsonObject)?.get("gateway_id") as? JsonPrimitive)?.contentOrNull
                    ?.takeIf { it.isNotEmpty() }?.let { add(it) }
            }
        }
        store.knownGatewayIds = NotificationE2E.knownGatewayIds(
            listed = if (listed.isEmpty()) store.knownGatewayIds else listed,
            previous = store.knownGatewayIds,
            holdsKeys = store.keysProvisioned,
        )
    }

    private fun devices(status: JsonObject): List<PairedDevice> =
        (status["devices"] as? JsonArray).orEmpty().mapNotNull { entry ->
            val device = entry as? JsonObject ?: return@mapNotNull null
            val installationId = device.string("installation_id")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            PairedDevice(
                installationId = installationId,
                name = device.string("device_name")?.takeIf { it.isNotEmpty() },
                isMain = device.boolean("main"),
                relayRejected = device.boolean("relay_rejected"),
                gatewayId = device.string("gateway_id"),
            )
        }

    private fun normalizedDashboard(base: String): String = try {
        DashboardUrl.normalize(base)
    } catch (_: IllegalArgumentException) {
        base.trim()
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }

    private fun JsonObject.boolean(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.booleanOrNull ?: false

    private companion object {
        const val E2E_PATH = "/api/plugins/conduit_push/e2e"
        const val E2E_ROTATE_PATH = "/api/plugins/conduit_push/e2e/rotate"
        const val PROFILES_PATH = "/api/profiles"
        const val KANBAN_PROFILES_PATH = "/api/plugins/kanban/profiles"
        const val PAIR_PATH = "/api/plugins/conduit_push/pair"
        const val PAIR_MAIN_PATH = "/api/plugins/conduit_push/pair/main"
        const val PAIR_REMOVE_PATH = "/api/plugins/conduit_push/pair/remove"
        const val WAITING_PATH = "/api/plugins/conduit_push/waiting"
        val UNSUPPORTED_HTTP_STATUSES = setOf(404, 405, 501)
    }
}
