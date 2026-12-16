package app.conduit.android.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.conduit.android.data.PulseQuietReason
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.push.ActivePushTransport
import app.conduit.android.push.E2EStatusSnapshot
import app.conduit.android.push.FirebaseRuntimeConfig
import app.conduit.android.push.FirebaseRuntimeConfigParseResult
import app.conduit.android.push.FirebaseRuntimeConfigParser
import app.conduit.android.push.NotificationBadgeMode
import app.conduit.android.push.NotificationDetail
import app.conduit.android.push.NotificationPreferences
import app.conduit.android.push.PairedDevice
import app.conduit.android.push.PairedGatewayInfo
import app.conduit.android.push.ProfilePairing
import app.conduit.android.push.PushException
import app.conduit.android.push.PushPairingClient
import app.conduit.android.push.PushTransportPreference
import app.conduit.android.push.UnifiedPushDistributor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URI
import java.net.URISyntaxException

/** Pulse quiet-mode snapshot displayed at the top of Settings > Notifications. */
data class PulseQuietStatus(
    val quietNow: PulseQuietReason? = null,
    val quietEndsAt: Long? = null,
)

/** Narrow Pulse quiet-mode contract so [PairingViewModel] stays Android-free and unit-testable. */
interface PulseQuietClient {
    suspend fun loadQuietState(): PulseQuietStatus
    suspend fun clearQuiet(): PulseQuietStatus
}

/** Inline banner feedback for action outcomes (test notification, E2EE rotation, gateway changes). */
data class NoticeFeedback(
    val message: String,
    val isPositive: Boolean = false,
    val isError: Boolean = false,
)

/**
 * Full Settings > Notifications state: master notifications switch, active push transport
 * (`Auto` / `Direct` / `UnifiedPush` / `FCM`), UnifiedPush distributor picker, lock-screen
 * privacy, E2EE key health & rotation, paired gateways, collapsible push relay URL, and
 * Pulse quiet-mode banner.
 */
data class PairingUiState(
    /** [PushPairingClient.isRegistered]: notifications are on. */
    val isRegistered: Boolean = false,
    /** Turning notifications on or off is in flight. */
    val working: Boolean = false,
    val notificationsError: String? = null,
    val detail: NotificationDetail = NotificationDetail.ChatNames,
    /** The relay the client holds. */
    val relayUrl: String = "",
    /** What the field holds: a draft until saved. */
    val relayDraft: String = "",
    val relayDraftInvalid: Boolean = false,
    /** This phone's own Firebase settings: drafts until saved (Advanced section). */
    val firebaseApiKeyDraft: String = "",
    val firebaseProjectIdDraft: String = "",
    val firebaseGcmSenderIdDraft: String = "",
    val firebaseApplicationIdDraft: String = "",
    val firebaseStorageBucketDraft: String = "",
    /** The pasted google-services.json, held only until it fills the drafts above. */
    val firebaseJsonDraft: String = "",
    /** Whether a Firebase configuration is stored on this phone (not merely drafted). */
    val hasStoredFirebaseConfig: Boolean = false,
    /** Outcome of the last Firebase settings import, save, or clear. */
    val firebaseConfigFeedback: NoticeFeedback? = null,
    /** iOS `pairing`: a Pair tap is in flight. */
    val pairing: Boolean = false,
    /** The profile the last Pair tap was for: what it did shows for that profile only. */
    val pairTapProfile: String? = null,
    val pairingError: String? = null,
    val pairingStatus: ProfilePairing = ProfilePairing.Unpaired,
    val devices: List<PairedDevice> = emptyList(),
    /** A status read is in flight: Try Again waits for it. */
    val readingStatus: Boolean = false,
    val statusError: String? = null,
    /** Preferred push delivery transport (`AUTO`, `DIRECT`, `UNIFIED_PUSH`, `FCM`). */
    val transportPreference: PushTransportPreference = PushTransportPreference.AUTO,
    /** Concrete transport currently resolved for this device. */
    val activeTransport: ActivePushTransport = ActivePushTransport.DIRECT,
    /** Whether Firebase Cloud Messaging is configured in this build/device. */
    val fcmAvailable: Boolean = false,
    /** Whether this build carries a baked-in Firebase project (`google-services.json`). */
    val hasBuiltInFirebase: Boolean = false,
    /** Whether this build includes a built-in FCM relay paired with its baked-in Firebase project. */
    val hasBuiltInFcmRelay: Boolean = false,
    /** Whether Direct Connection polling is currently armed. */
    val directEnabled: Boolean = false,
    /** Installed UnifiedPush distributors discovered on this device. */
    val distributors: List<UnifiedPushDistributor> = emptyList(),
    /** Selected UnifiedPush distributor package name, if any. */
    val selectedDistributor: String? = null,
    /** UnifiedPush endpoint URL delivered by the distributor, if any. */
    val unifiedPushEndpoint: String? = null,
    val distributorError: String? = null,
    /** Local E2E encryption key status and rotation metadata. */
    val e2eStatus: E2EStatusSnapshot = E2EStatusSnapshot(),
    val rotatingKeys: Boolean = false,
    val e2eFeedback: NoticeFeedback? = null,
    /** Paired gateways reported by the active profile. */
    val pairedGateways: List<PairedGatewayInfo> = emptyList(),
    /** Gateway currently undergoing a Set Main or Remove request. */
    val gatewayActionId: String? = null,
    val gatewayFeedback: NoticeFeedback? = null,
    /** Feedback from the local/server Send Test Notification action. */
    val testNotificationFeedback: NoticeFeedback? = null,
    /** Active Pulse quiet reason, or null when Pulse is not quieted. */
    val pulseQuietNow: PulseQuietReason? = null,
    /** Epoch ms when Pulse quiet time ends, if known. */
    val pulseQuietEndsAt: Long? = null,
    val resumingPulse: Boolean = false,
    val pulseError: String? = null,
    /** Per-type notification preferences honored across Direct, UnifiedPush, and FCM. */
    val notificationPreferences: NotificationPreferences = NotificationPreferences(),
    /** App icon badge mode (Chats & waits / Needs you only / Off). */
    val badgeMode: NotificationBadgeMode = NotificationBadgeMode.Chats,
    /** Whether Direct Connection keeps a quiet live background service running. */
    val liveBackgroundEnabled: Boolean = true,
) {
    /** iOS holds the Pair button while pairing, while the service works, and with notifications off. */
    val pairDisabled: Boolean
        get() = pairing || working || !isRegistered

    val relayDraftUnsaved: Boolean
        get() = relayDraft.trim() != relayUrl.trim()

    /** Whether FCM is using Conduit's built-in relay (no custom URL or custom Firebase override). */
    val usingBuiltInFcmRelay: Boolean
        get() = hasBuiltInFcmRelay && relayUrl.isBlank() && !hasStoredFirebaseConfig

    /** Whether FCM has a usable relay URL (custom URL or matching built-in relay). */
    val hasEffectiveFcmRelay: Boolean
        get() = relayUrl.isNotBlank() || usingBuiltInFcmRelay

    /**
     * The green line after a pairing, for the profile the tap was for and
     * not while it runs; the error takes its place when there is one.
     */
    fun outcomeShownFor(profile: String): Boolean = pairTapProfile == profile && !pairing
}

/**
 * Settings > Notifications, against a [PushPairingClient] and optional [PulseQuietClient].
 * No Android Context: the screen asks for POST_NOTIFICATIONS and calls [enable] once
 * it is granted, or [onPermissionDenied].
 */
class PairingViewModel(
    private val client: PushPairingClient,
    private val profile: String,
    private val pulseQuietClient: PulseQuietClient? = null,
    /**
     * The package a pasted google-services.json must be for. The screen
     * passes its context's package name; the default is this app's
     * applicationId (`app/build.gradle.kts`), for Android-free tests.
     */
    private val applicationId: String = "app.conduit.android",
) : ViewModel() {

    private val storedFirebaseConfig = client.firebaseRuntimeConfig()?.normalized()

    private val _state = MutableStateFlow(
        PairingUiState(
            isRegistered = client.isRegistered.value,
            detail = client.detail.value,
            relayUrl = client.relayUrl.value,
            relayDraft = client.relayUrl.value,
            firebaseApiKeyDraft = storedFirebaseConfig?.apiKey.orEmpty(),
            firebaseProjectIdDraft = storedFirebaseConfig?.projectId.orEmpty(),
            firebaseGcmSenderIdDraft = storedFirebaseConfig?.gcmSenderId.orEmpty(),
            firebaseApplicationIdDraft = storedFirebaseConfig?.applicationId.orEmpty(),
            firebaseStorageBucketDraft = storedFirebaseConfig?.storageBucket.orEmpty(),
            hasStoredFirebaseConfig = storedFirebaseConfig != null,
            transportPreference = client.transportPreference.value,
            activeTransport = client.activeTransport(),
            fcmAvailable = client.isFirebaseAvailable(),
            hasBuiltInFirebase = client.hasBuiltInFirebase(),
            hasBuiltInFcmRelay = client.hasBuiltInFcmRelay(),
            directEnabled = client.directEnabled.value,
            distributors = client.availableUnifiedPushDistributors(),
            selectedDistributor = client.unifiedPushDistributor.value,
            unifiedPushEndpoint = client.unifiedPushEndpoint.value,
            e2eStatus = client.e2eStatus(),
            pairedGateways = client.pairedGatewaysSnapshot(),
            notificationPreferences = client.notificationPreferences.value,
            badgeMode = client.badgeMode.value,
            liveBackgroundEnabled = client.liveBackgroundEnabled.value,
        ),
    )
    val state: StateFlow<PairingUiState> = _state.asStateFlow()

    /** Bumped by each read, so only the newest one lands. */
    private var readToken = 0

    /** Serializes rapid preference toggles so relay PUTs never land out of order. */
    private val prefsSyncMutex = Mutex()
    private var prefsSyncJob: Job? = null

    init {
        viewModelScope.launch {
            client.detail.collect { detail -> _state.update { it.copy(detail = detail) } }
        }
        viewModelScope.launch {
            client.isRegistered.collect { registered ->
                _state.update {
                    it.copy(
                        isRegistered = registered,
                        activeTransport = client.activeTransport(),
                    )
                }
                if (registered) {
                    loadStatus()
                } else {
                    readToken += 1
                    _state.update {
                        it.copy(
                            pairingStatus = ProfilePairing.Unpaired,
                            devices = emptyList(),
                            pairedGateways = emptyList(),
                            readingStatus = false,
                            statusError = null,
                        )
                    }
                }
            }
        }
        viewModelScope.launch {
            client.relayUrl.collect { url ->
                _state.update {
                    it.copy(
                        relayUrl = url,
                        activeTransport = client.activeTransport(),
                    )
                }
            }
        }
        viewModelScope.launch {
            client.transportPreference.collect { pref ->
                _state.update {
                    it.copy(
                        transportPreference = pref,
                        activeTransport = client.activeTransport(),
                    )
                }
            }
        }
        viewModelScope.launch {
            client.activeTransportState.collect { active ->
                _state.update { it.copy(activeTransport = active) }
            }
        }
        viewModelScope.launch {
            client.directEnabled.collect { enabled ->
                _state.update { it.copy(directEnabled = enabled) }
            }
        }
        viewModelScope.launch {
            client.unifiedPushDistributor.collect { distributor ->
                _state.update {
                    it.copy(
                        selectedDistributor = distributor,
                        activeTransport = client.activeTransport(),
                    )
                }
            }
        }
        viewModelScope.launch {
            client.unifiedPushEndpoint.collect { endpoint ->
                _state.update { it.copy(unifiedPushEndpoint = endpoint) }
            }
        }
        viewModelScope.launch {
            client.e2eStatusState.collect { snapshot ->
                _state.update { it.copy(e2eStatus = snapshot) }
            }
        }
        viewModelScope.launch {
            client.pairedGateways.collect { gateways ->
                _state.update { it.copy(pairedGateways = gateways) }
            }
        }
        viewModelScope.launch {
            client.notificationPreferences.collect { prefs ->
                _state.update { it.copy(notificationPreferences = prefs) }
            }
        }
        viewModelScope.launch {
            client.badgeMode.collect { mode ->
                _state.update { it.copy(badgeMode = mode) }
            }
        }
        viewModelScope.launch {
            client.liveBackgroundEnabled.collect { enabled ->
                _state.update { it.copy(liveBackgroundEnabled = enabled) }
            }
        }
        if (pulseQuietClient != null) {
            loadPulseQuiet()
        }
    }

    /** Refreshes distributors, E2EE status, Pulse quiet mode, and (when enabled) pairing status. */
    fun refreshAll() {
        refreshDistributors()
        _state.update {
            it.copy(
                e2eStatus = client.e2eStatus(),
                fcmAvailable = client.isFirebaseAvailable(),
                activeTransport = client.activeTransport(),
            )
        }
        loadPulseQuiet()
        if (_state.value.isRegistered) {
            loadStatus()
        }
    }

    /** The screen has POST_NOTIFICATIONS (or needs none): turn notifications on. */
    fun enable() = switchNotifications { client.enable() }

    fun disable() = switchNotifications { client.disable() }

    fun setDetail(detail: NotificationDetail) {
        if (detail == _state.value.detail) return
        _state.update { it.copy(notificationsError = null) }
        viewModelScope.launch {
            try {
                client.setDetail(detail)
            } catch (e: PushException) {
                _state.update { it.copy(notificationsError = e.message) }
            }
        }
    }

    /** Updates per-type notification preferences (Direct, UnifiedPush, and FCM), serialized in order. */
    fun updateNotificationPreferences(transform: (NotificationPreferences) -> NotificationPreferences) {
        val updated = transform(_state.value.notificationPreferences)
        if (updated == _state.value.notificationPreferences) return
        _state.update { it.copy(notificationPreferences = updated, notificationsError = null) }
        prefsSyncJob?.cancel()
        prefsSyncJob = viewModelScope.launch {
            prefsSyncMutex.withLock {
                try {
                    client.setNotificationPreferences(_state.value.notificationPreferences)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: PushException) {
                    _state.update { it.copy(notificationsError = e.message) }
                }
            }
        }
    }

    /** Updates the app icon badge counting mode. */
    fun setBadgeMode(mode: NotificationBadgeMode) {
        if (mode == _state.value.badgeMode) return
        client.setBadgeMode(mode)
        _state.update { it.copy(badgeMode = mode) }
    }

    /** Toggles persistent live background Direct Connection delivery. */
    fun setLiveBackgroundEnabled(enabled: Boolean) {
        if (enabled == _state.value.liveBackgroundEnabled) return
        client.setLiveBackgroundEnabled(enabled)
        _state.update { it.copy(liveBackgroundEnabled = enabled) }
    }

    /** Switches preferred push transport (`AUTO` / `DIRECT` / `UNIFIED_PUSH` / `FCM`). */
    fun setTransportPreference(preference: PushTransportPreference) {
        if (_state.value.working) return
        val wasRegistered = _state.value.isRegistered
        client.setTransportPreference(preference)
        _state.update {
            it.copy(
                transportPreference = preference,
                activeTransport = client.activeTransport(),
                fcmAvailable = client.isFirebaseAvailable(),
                distributors = client.availableUnifiedPushDistributors(),
                notificationsError = null,
                distributorError = null,
            )
        }
        if (wasRegistered) {
            switchNotifications { client.reconcileActiveTransport() }
        }
    }

    /** Re-queries installed UnifiedPush distributors on this device. */
    fun refreshDistributors() {
        _state.update {
            it.copy(
                distributors = client.availableUnifiedPushDistributors(),
                activeTransport = client.activeTransport(),
                fcmAvailable = client.isFirebaseAvailable(),
                distributorError = null,
            )
        }
    }

    /** Selects (or clears when null) a UnifiedPush distributor. */
    fun selectUnifiedPushDistributor(packageName: String?) {
        if (_state.value.working) return
        val normalized = packageName?.trim()?.takeIf { it.isNotEmpty() }
        val ok = client.selectUnifiedPushDistributor(normalized)
        if (ok) {
            _state.update {
                it.copy(
                    selectedDistributor = normalized,
                    unifiedPushEndpoint = client.unifiedPushEndpoint.value,
                    activeTransport = client.activeTransport(),
                    distributorError = null,
                    notificationsError = null,
                )
            }
        } else {
            _state.update {
                it.copy(
                    distributorError = tr("Couldn't register with that UnifiedPush distributor."),
                )
            }
        }
    }

    /** Posts a test notification working across Direct, UnifiedPush, and FCM modes. */
    fun sendTestNotification() {
        val sent = client.sendLocalTestNotification()
        _state.update {
            it.copy(
                testNotificationFeedback = if (sent) {
                    NoticeFeedback(
                        message = tr("Test notification sent. Check your notification shade."),
                        isPositive = true,
                    )
                } else {
                    NoticeFeedback(
                        message = tr("Couldn't post a test notification. Check Android notification permissions."),
                        isError = true,
                    )
                },
            )
        }
    }

    /** Rotates E2EE push keys for [profile], degrading gracefully when the host lacks `/e2e/rotate`. */
    fun rotateE2EKeys() {
        if (_state.value.rotatingKeys || _state.value.working) return
        _state.update { it.copy(rotatingKeys = true, e2eFeedback = null) }
        viewModelScope.launch {
            try {
                val rotated = client.rotateE2EKeys(profile)
                _state.update {
                    it.copy(
                        rotatingKeys = false,
                        e2eStatus = client.e2eStatus(),
                        e2eFeedback = if (rotated) {
                            NoticeFeedback(
                                message = tr("Encryption keys rotated. New pushes will use the fresh key."),
                                isPositive = true,
                            )
                        } else {
                            NoticeFeedback(
                                message = tr("This Hermes host plugin does not support /e2e/rotate yet. Your existing key remains active."),
                            )
                        },
                    )
                }
            } catch (e: PushException) {
                _state.update {
                    it.copy(
                        rotatingKeys = false,
                        e2eStatus = client.e2eStatus(),
                        e2eFeedback = NoticeFeedback(
                            message = e.message ?: tr("Couldn't rotate encryption keys."),
                            isError = true,
                        ),
                    )
                }
            }
        }
    }

    /** Promotes [gateway] to main gateway for incoming calls. */
    fun setMainGateway(gateway: PairedGatewayInfo) {
        if (_state.value.gatewayActionId != null || _state.value.working) return
        _state.update { it.copy(gatewayActionId = gateway.gatewayId, gatewayFeedback = null) }
        viewModelScope.launch {
            try {
                val updated = client.setMainGateway(profile, gateway.gatewayId, gateway.installationId)
                _state.update { current ->
                    current.copy(
                        gatewayActionId = null,
                        pairedGateways = if (updated) {
                            current.pairedGateways.map { it.copy(isMain = it.gatewayId == gateway.gatewayId) }
                        } else {
                            current.pairedGateways
                        },
                        gatewayFeedback = if (updated) {
                            NoticeFeedback(
                                message = trf(
                                    "%s is now the main gateway for incoming calls.",
                                    gateway.deviceName ?: gateway.gatewayId.take(12),
                                ),
                                isPositive = true,
                            )
                        } else {
                            NoticeFeedback(
                                message = tr("This Hermes host plugin does not support switching the main gateway yet."),
                            )
                        },
                    )
                }
                if (updated && _state.value.isRegistered) {
                    loadStatus()
                }
            } catch (e: PushException) {
                _state.update {
                    it.copy(
                        gatewayActionId = null,
                        gatewayFeedback = NoticeFeedback(
                            message = e.message ?: tr("Couldn't update the main gateway."),
                            isError = true,
                        ),
                    )
                }
            }
        }
    }

    /** Removes [gateway] from this profile's paired gateways. */
    fun removeGateway(gateway: PairedGatewayInfo) {
        if (_state.value.gatewayActionId != null || _state.value.working) return
        _state.update { it.copy(gatewayActionId = gateway.gatewayId, gatewayFeedback = null) }
        viewModelScope.launch {
            try {
                val removed = client.removeGatewayPairing(profile, gateway.gatewayId, gateway.installationId)
                _state.update { current ->
                    current.copy(
                        gatewayActionId = null,
                        pairedGateways = if (removed) {
                            current.pairedGateways.filterNot { it.gatewayId == gateway.gatewayId }
                        } else {
                            current.pairedGateways
                        },
                        e2eStatus = client.e2eStatus(),
                        gatewayFeedback = if (removed) {
                            NoticeFeedback(
                                message = trf(
                                    "Removed %s from paired gateways.",
                                    gateway.deviceName ?: gateway.gatewayId.take(12),
                                ),
                                isPositive = true,
                            )
                        } else {
                            NoticeFeedback(
                                message = tr("This Hermes host plugin does not support removing pairings remotely yet."),
                            )
                        },
                    )
                }
                if (removed && _state.value.isRegistered) {
                    loadStatus()
                }
            } catch (e: PushException) {
                _state.update {
                    it.copy(
                        gatewayActionId = null,
                        gatewayFeedback = NoticeFeedback(
                            message = e.message ?: tr("Couldn't remove paired gateway."),
                            isError = true,
                        ),
                    )
                }
            }
        }
    }

    /** Checks whether Pulse is currently quieted; silently ignores unavailability. */
    fun loadPulseQuiet() {
        val pulse = pulseQuietClient ?: return
        viewModelScope.launch {
            try {
                val status = pulse.loadQuietState()
                _state.update {
                    it.copy(
                        pulseQuietNow = status.quietNow,
                        pulseQuietEndsAt = status.quietEndsAt,
                        pulseError = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Pulse is optional; never fail the Notifications screen if Pulse is unavailable.
            }
        }
    }

    /** Clears Pulse's active quiet-until spell so Pulse notifications resume immediately. */
    fun resumePulse() {
        val pulse = pulseQuietClient ?: return
        if (_state.value.resumingPulse) return
        _state.update { it.copy(resumingPulse = true, pulseError = null) }
        viewModelScope.launch {
            try {
                val updated = pulse.clearQuiet()
                _state.update {
                    it.copy(
                        resumingPulse = false,
                        pulseQuietNow = updated.quietNow,
                        pulseQuietEndsAt = updated.quietEndsAt,
                        pulseError = null,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _state.update {
                    it.copy(
                        resumingPulse = false,
                        pulseError = e.message?.takeIf { msg -> msg.isNotBlank() }
                            ?: tr("Couldn't resume Pulse notifications."),
                    )
                }
            }
        }
    }

    /** The user refused POST_NOTIFICATIONS. */
    fun onPermissionDenied() {
        _state.update { it.copy(notificationsError = tr("Notifications denied")) }
    }

    private fun switchNotifications(run: suspend () -> Unit) {
        if (_state.value.working) return
        _state.update { it.copy(working = true, notificationsError = null) }
        viewModelScope.launch {
            try {
                run()
                _state.update {
                    it.copy(
                        working = false,
                        activeTransport = client.activeTransport(),
                        e2eStatus = client.e2eStatus(),
                        distributors = client.availableUnifiedPushDistributors(),
                    )
                }
            } catch (e: PushException) {
                _state.update { it.copy(working = false, notificationsError = e.message) }
            }
        }
    }

    /** iOS `oneTapPairing`'s Pair button: pair, then read the status again. */
    fun pair() {
        if (_state.value.pairDisabled) return
        _state.update { it.copy(pairing = true, pairTapProfile = profile, pairingError = null) }
        viewModelScope.launch {
            val error = try {
                client.pair(profile)
                null
            } catch (e: PushException) {
                e.message
            }
            _state.update {
                it.copy(
                    pairing = false,
                    pairingError = error ?: it.pairingError,
                    e2eStatus = client.e2eStatus(),
                    activeTransport = client.activeTransport(),
                )
            }
            // Read the client directly, not the mirrored state: a Direct
            // pairing arms registration inside pair(), and the collector
            // mirroring it into _state may not have run yet.
            if (client.isRegistered.value) {
                loadStatus()
            }
        }
    }

    /** Reads the profile's pairing and devices (also Try Again). */
    fun loadStatus() {
        readToken += 1
        val token = readToken
        _state.update { it.copy(readingStatus = true) }
        viewModelScope.launch {
            try {
                val status = client.status(profile)
                if (token != readToken) return@launch
                _state.update {
                    it.copy(
                        readingStatus = false,
                        pairingStatus = status.pairing,
                        devices = status.devices,
                        pairedGateways = client.pairedGatewaysSnapshot(),
                        e2eStatus = client.e2eStatus(),
                        statusError = null,
                    )
                }
            } catch (e: PushException) {
                if (token != readToken) return@launch
                _state.update { it.copy(readingStatus = false, statusError = e.message) }
            }
        }
    }

    fun setRelayDraft(text: String) {
        _state.update { it.copy(relayDraft = text, relayDraftInvalid = false) }
    }

    /** iOS `saveRelay`: only a valid value becomes the relay. */
    fun saveRelay() {
        if (_state.value.working) return
        val value = _state.value.relayDraft.trim()
        if (!isValidRelayInput(value)) {
            _state.update { it.copy(relayDraftInvalid = true) }
            return
        }
        _state.update { it.copy(relayDraft = value, relayDraftInvalid = false) }
        val wasRegistered = _state.value.isRegistered
        client.setRelayUrl(value)
        _state.update { it.copy(activeTransport = client.activeTransport()) }
        if (wasRegistered) {
            switchNotifications { client.reconcileActiveTransport() }
        }
    }

    fun setFirebaseApiKeyDraft(text: String) {
        _state.update { it.copy(firebaseApiKeyDraft = text, firebaseConfigFeedback = null) }
    }

    fun setFirebaseProjectIdDraft(text: String) {
        _state.update { it.copy(firebaseProjectIdDraft = text, firebaseConfigFeedback = null) }
    }

    fun setFirebaseGcmSenderIdDraft(text: String) {
        _state.update { it.copy(firebaseGcmSenderIdDraft = text, firebaseConfigFeedback = null) }
    }

    fun setFirebaseApplicationIdDraft(text: String) {
        _state.update { it.copy(firebaseApplicationIdDraft = text, firebaseConfigFeedback = null) }
    }

    fun setFirebaseStorageBucketDraft(text: String) {
        _state.update { it.copy(firebaseStorageBucketDraft = text, firebaseConfigFeedback = null) }
    }

    fun setFirebaseJsonDraft(text: String) {
        _state.update { it.copy(firebaseJsonDraft = text, firebaseConfigFeedback = null) }
    }

    /**
     * Fills the Firebase drafts from the pasted google-services.json.
     * Nothing is stored here: the person reviews the filled settings and
     * saves them with [saveFirebaseConfig].
     */
    fun importFirebaseConfigJson() {
        applyFirebaseConfigJson(_state.value.firebaseJsonDraft)
    }

    private fun applyFirebaseConfigJson(raw: String) {
        when (val result = FirebaseRuntimeConfigParser.parse(raw, applicationId)) {
            is FirebaseRuntimeConfigParseResult.Success -> {
                val config = result.config
                _state.update {
                    it.copy(
                        firebaseApiKeyDraft = config.apiKey,
                        firebaseProjectIdDraft = config.projectId,
                        firebaseGcmSenderIdDraft = config.gcmSenderId,
                        firebaseApplicationIdDraft = config.applicationId,
                        firebaseStorageBucketDraft = config.storageBucket.orEmpty(),
                        firebaseJsonDraft = "",
                        firebaseConfigFeedback = NoticeFeedback(
                            message = tr("Filled Firebase settings from google-services.json. Check them below, then tap Save Firebase settings."),
                            isPositive = true,
                        ),
                    )
                }
            }
            is FirebaseRuntimeConfigParseResult.Failure -> {
                val message = when (result.reason) {
                    FirebaseRuntimeConfigParseResult.FailureReason.MALFORMED_JSON ->
                        tr("That google-services.json isn't valid JSON. Paste the file contents again.")
                    FirebaseRuntimeConfigParseResult.FailureReason.NO_MATCHING_CLIENT ->
                        tr("That google-services.json has no Android app matching this app. Download the google-services.json for Conduit and paste it again.")
                    FirebaseRuntimeConfigParseResult.FailureReason.MISSING_FIELD ->
                        tr("That google-services.json is missing required Firebase settings. Paste the complete file again.")
                }
                _state.update {
                    it.copy(
                        firebaseJsonDraft = "",
                        firebaseConfigFeedback = NoticeFeedback(message, isError = true),
                    )
                }
            }
        }
    }

    /**
     * Fills the Firebase drafts from a google-services.json chosen in the
     * system file picker. [text] is null when the file could not be read
     * (too large, empty, or the provider refused the stream); nothing is
     * stored either way — the person reviews the filled settings and saves
     * them with [saveFirebaseConfig].
     */
    fun importFirebaseConfigFile(text: String?) {
        if (text == null) {
            _state.update {
                it.copy(
                    firebaseJsonDraft = "",
                    firebaseConfigFeedback = NoticeFeedback(
                        tr("That file couldn't be read. Choose the google-services.json you downloaded from the Firebase console."),
                        isError = true,
                    ),
                )
            }
            return
        }
        applyFirebaseConfigJson(text)
    }

    /** Stores the drafted Firebase settings on this phone, when they are complete. */
    fun saveFirebaseConfig() {
        if (_state.value.working) return
        val state = _state.value
        val config = FirebaseRuntimeConfig(
            apiKey = state.firebaseApiKeyDraft,
            projectId = state.firebaseProjectIdDraft,
            gcmSenderId = state.firebaseGcmSenderIdDraft,
            applicationId = state.firebaseApplicationIdDraft,
            storageBucket = state.firebaseStorageBucketDraft,
        ).normalized()
        if (!config.isValid()) {
            _state.update {
                it.copy(
                    firebaseConfigFeedback = NoticeFeedback(
                        message = tr("Enter the Firebase API key, project ID, sender ID, and app ID, then save."),
                        isError = true,
                    ),
                )
            }
            return
        }
        _state.update { it.copy(working = true, notificationsError = null, firebaseConfigFeedback = null) }
        viewModelScope.launch {
            var saveError: String? = null
            try {
                client.saveFirebaseRuntimeConfig(config)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                saveError = t.message
            }
            val saved = client.firebaseRuntimeConfig()?.normalized() == config
            _state.update {
                it.copy(
                    working = false,
                    isRegistered = client.isRegistered.value,
                    firebaseApiKeyDraft = if (saved) config.apiKey else it.firebaseApiKeyDraft,
                    firebaseProjectIdDraft = if (saved) config.projectId else it.firebaseProjectIdDraft,
                    firebaseGcmSenderIdDraft = if (saved) config.gcmSenderId else it.firebaseGcmSenderIdDraft,
                    firebaseApplicationIdDraft = if (saved) config.applicationId else it.firebaseApplicationIdDraft,
                    firebaseStorageBucketDraft = if (saved) config.storageBucket.orEmpty() else it.firebaseStorageBucketDraft,
                    hasStoredFirebaseConfig = client.firebaseRuntimeConfig() != null,
                    fcmAvailable = client.isFirebaseAvailable(),
                    activeTransport = client.activeTransport(),
                    notificationsError = saveError,
                    firebaseConfigFeedback = if (saved) {
                        NoticeFeedback(
                            message = tr("Firebase settings saved on this phone."),
                            isPositive = true,
                        )
                    } else {
                        NoticeFeedback(
                            message = tr("Enter the Firebase API key, project ID, sender ID, and app ID, then save."),
                            isError = true,
                        )
                    },
                )
            }
        }
    }

    /** Clears this phone's stored Firebase settings and every draft. */
    fun clearFirebaseConfig() {
        if (_state.value.working) return
        _state.update { it.copy(working = true) }
        viewModelScope.launch {
            var clearError: String? = null
            try {
                client.clearFirebaseRuntimeConfig()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // Anything else must still clear `working` below instead
                // of wedging every later save behind the guard.
                clearError = t.message
            }
            val cleared = client.firebaseRuntimeConfig() == null
            _state.update {
                it.copy(
                    working = false,
                    notificationsError = clearError,
                    firebaseApiKeyDraft = if (cleared) "" else it.firebaseApiKeyDraft,
                    firebaseProjectIdDraft = if (cleared) "" else it.firebaseProjectIdDraft,
                    firebaseGcmSenderIdDraft = if (cleared) "" else it.firebaseGcmSenderIdDraft,
                    firebaseApplicationIdDraft = if (cleared) "" else it.firebaseApplicationIdDraft,
                    firebaseStorageBucketDraft = if (cleared) "" else it.firebaseStorageBucketDraft,
                    firebaseJsonDraft = if (cleared) "" else it.firebaseJsonDraft,
                    hasStoredFirebaseConfig = !cleared,
                    fcmAvailable = client.isFirebaseAvailable(),
                    activeTransport = client.activeTransport(),
                    firebaseConfigFeedback = if (cleared) {
                        NoticeFeedback(message = tr("Firebase settings cleared from this phone."))
                    } else {
                        NoticeFeedback(
                            message = tr("Couldn't clear the Firebase settings from this phone."),
                            isError = true,
                        )
                    },
                )
            }
        }
    }
}

/**
 * iOS `PushNotificationService.isValidRelayInput`: blank, or a URL with a
 * host that is HTTPS, or HTTP to a loopback host.
 */
internal fun isValidRelayInput(value: String): Boolean {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return true
    val uri = try {
        URI(trimmed)
    } catch (e: URISyntaxException) {
        return false
    }
    val host = uri.host?.lowercase()?.removeSurrounding("[", "]")
    if (host.isNullOrEmpty()) return false
    return when (uri.scheme?.lowercase()) {
        "https" -> true
        "http" -> host == "localhost" || host == "127.0.0.1" || host == "::1"
        else -> false
    }
}
