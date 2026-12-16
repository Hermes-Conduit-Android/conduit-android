package app.conduit.android.push

import app.conduit.android.data.tr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject

/** Who a profile's notifications go to (iOS `ProfilePairing`). */
enum class ProfilePairing { Unpaired, ThisDevice, OtherDevice }

/** One device a profile's notifications go to (iOS `PairedDevice`). */
data class PairedDevice(
    val installationId: String,
    val name: String?,
    val isMain: Boolean,
    val relayRejected: Boolean,
    val gatewayId: String? = null,
)

/**
 * How much a notification says: Settings > Notifications' "Show in
 * notifications" (iOS `NotificationDetail`, #1415). Stored as the relay's two
 * flags. Only [Previews] shows an approval's command, so only it offers Approve.
 */
enum class NotificationDetail(private val titleEn: String, private val captionEn: String) {
    Generic("Generic", "Notifications say only what happened, like “Response ready”."),
    ChatNames(
        "Chat names",
        "Notifications name the chat, project, scheduled job or workstream they come from, and the bot, without what Hermes said.",
    ),
    Previews(
        "Full previews",
        "Notifications name the chat, project, scheduled job or workstream they come from, and the bot, and show what Hermes said. An approval shows its command, so you can approve it from the notification.",
    ),;
    val title: String get() = tr(titleEn)
    val caption: String get() = tr(captionEn)
}

data class PairingStatus(val pairing: ProfilePairing, val devices: List<PairedDevice> = emptyList())

/** Summary of local E2E notification encryption keys for Settings > Notifications. */
data class E2EStatusSnapshot(
    val hasKeys: Boolean = false,
    val activeKeyCount: Int = 0,
    val currentKid: String? = null,
    val currentKeyCreatedAtMs: Long? = null,
    val lastRotatedAtMs: Long? = null,
    val isRotating: Boolean = false,
)

/** One paired gateway entry surfaced for multi-device management (Set Main / Remove). */
data class PairedGatewayInfo(
    val gatewayId: String,
    val installationId: String,
    val deviceName: String?,
    val isMain: Boolean,
    val relayRejected: Boolean = false,
    val isThisDevice: Boolean = false,
)

/** Result of querying `GET /api/plugins/conduit_push/waiting`. */
data class WaitingSnapshot(
    val waitingCount: Int,
    val questionsCount: Int,
    val supported: Boolean = true,
    val raw: JsonObject = JsonObject(emptyMap()),
)

/** A failure whose message can be shown to the user as is. */
class PushException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * What the notification and pairing screens call. Every suspend function
 * throws [PushException] on failure.
 *
 * New transport, E2E rotation, and gateway-management members carry safe
 * defaults so existing test fakes stay source-compatible.
 */
interface PushPairingClient {
    /** The push relay this phone registers with; empty until one is set. */
    val relayUrl: StateFlow<String>

    /** Whether notifications are turned on (via Direct Connection, UnifiedPush, or FCM relay). */
    val isRegistered: StateFlow<Boolean>

    fun setRelayUrl(url: String)

    /** What this phone's notifications show; [NotificationDetail.ChatNames] until registered. */
    val detail: StateFlow<NotificationDetail>

    /** Changes what notifications show, here at once and then on the relay. */
    suspend fun setDetail(detail: NotificationDetail)

    /** Turns notifications on using the resolved transport.
     *  The caller asks for POST_NOTIFICATIONS first. */
    suspend fun enable()

    /** Alias for [enable] matching Stage 2 UI naming. */
    suspend fun enableNotifications() = enable()

    /** Turns notifications off, disarms Direct Connection, and removes any relay registration. */
    suspend fun disable()

    /** The plugin's `GET /e2e` for [profile], answered for this phone. */
    suspend fun status(profile: String): PairingStatus

    /** Pairs [profile] with this phone (or activates Direct Connection when in Direct/Auto mode). */
    suspend fun pair(profile: String)

    /** User's preferred push transport (`AUTO`, `DIRECT`, `UNIFIED_PUSH`, `FCM`). */
    val transportPreference: StateFlow<PushTransportPreference>
        get() = MutableStateFlow(PushTransportPreference.AUTO)

    /** Currently resolved active transport. */
    val activeTransportState: StateFlow<ActivePushTransport>
        get() = MutableStateFlow(ActivePushTransport.DIRECT)

    /** Whether Direct Connection polling is currently enabled. */
    val directEnabled: StateFlow<Boolean>
        get() = MutableStateFlow(false)

    /** Currently chosen UnifiedPush distributor package name, or null. */
    val unifiedPushDistributor: StateFlow<String?>
        get() = MutableStateFlow(null)

    /** Currently registered UnifiedPush endpoint URL, or null. */
    val unifiedPushEndpoint: StateFlow<String?>
        get() = MutableStateFlow(null)

    /** Reactive E2E key health and rotation timestamp snapshot. */
    val e2eStatusState: StateFlow<E2EStatusSnapshot>
        get() = MutableStateFlow(E2EStatusSnapshot())

    /** Reactive paired gateways list for the active profile. */
    val pairedGateways: StateFlow<List<PairedGatewayInfo>>
        get() = MutableStateFlow(emptyList())

    /** Per-type notification preferences honored across Direct, UnifiedPush, and FCM. */
    val notificationPreferences: StateFlow<NotificationPreferences>
        get() = MutableStateFlow(NotificationPreferences())

    /** App icon badge counting mode (Chats & waits / Needs you only / Off). */
    val badgeMode: StateFlow<NotificationBadgeMode>
        get() = MutableStateFlow(NotificationBadgeMode.Chats)

    /** Whether live background Direct delivery (`DirectNotificationService`) is enabled. */
    val liveBackgroundEnabled: StateFlow<Boolean>
        get() = MutableStateFlow(true)

    /** Updates per-type notification preferences locally and syncs to the relay when registered. */
    suspend fun setNotificationPreferences(preferences: NotificationPreferences) {}

    /** Updates the app icon badge counting mode. */
    fun setBadgeMode(mode: NotificationBadgeMode) {}

    /** Toggles persistent live background Direct Connection delivery. */
    fun setLiveBackgroundEnabled(enabled: Boolean) {}

    /** Resolves and returns the active push transport right now. */
    fun activeTransport(): ActivePushTransport = activeTransportState.value

    /** Updates the preferred push transport and reconciles Direct/UnifiedPush state. */
    fun setTransportPreference(preference: PushTransportPreference) {}

    /** Explicitly turns Direct Connection host polling on or off. */
    fun setDirectEnabled(enabled: Boolean) {}

    /** Discovers installed UnifiedPush distributors on this device. */
    fun availableUnifiedPushDistributors(): List<UnifiedPushDistributor> = emptyList()

    /** Selects (or clears when null) a UnifiedPush distributor and sends REGISTER/UNREGISTER. */
    fun selectUnifiedPushDistributor(packageName: String?): Boolean = false

    /** Posts a local Android test notification honoring notification channels. */
    fun sendLocalTestNotification(): Boolean = false

    /** Whether Firebase Cloud Messaging is configured and available in this build/device. */
    fun isFirebaseAvailable(): Boolean = false

    /** Whether this build carries a baked-in Firebase project (`google-services.json`). */
    fun hasBuiltInFirebase(): Boolean = false

    /** Whether this build includes a built-in FCM relay paired with its baked-in Firebase project. */
    fun hasBuiltInFcmRelay(): Boolean = false

    /** This phone's own stored runtime Firebase configuration, or null when none is stored. */
    fun firebaseRuntimeConfig(): FirebaseRuntimeConfig? = null

    /**
     * Stores [config] as this phone's runtime Firebase configuration
     * (null clears it). Returns false — storing nothing — when [config]
     * is present but invalid.
     */
    fun setFirebaseRuntimeConfig(config: FirebaseRuntimeConfig?): Boolean = false

    /**
     * Stores [config] as this phone's runtime Firebase configuration, retiring
     * any existing FCM registration and deleting its token while the previous
     * Firebase app is still active, then reconciling the active transport when
     * notifications were armed.
     */
    suspend fun saveFirebaseRuntimeConfig(config: FirebaseRuntimeConfig): Boolean =
        if (setFirebaseRuntimeConfig(config)) {
            if (isRegistered.value) reconcileActiveTransport()
            true
        } else {
            false
        }

    /**
     * Reconciles the armed transport with the resolved one after a
     * configuration or preference change flipped it. The synchronous
     * setters only refresh the resolved state, so registering, arming,
     * or retiring a transport here keeps the two from splitting.
     */
    suspend fun reconcileActiveTransport() {}

    /**
     * Clears the stored runtime Firebase configuration, retiring any
     * registration it backed before the configuration goes.
     */
    suspend fun clearFirebaseRuntimeConfig(): Boolean = setFirebaseRuntimeConfig(null)

    /** Current E2E key status snapshot. */
    fun e2eStatus(): E2EStatusSnapshot = e2eStatusState.value

    /** Current paired gateways snapshot. */
    fun pairedGatewaysSnapshot(): List<PairedGatewayInfo> = pairedGateways.value

    /**
     * Rotates the E2E notification encryption key for [profile] via
     * `POST /api/plugins/conduit_push/e2e/rotate`, degrading gracefully to v1
     * handover or `false` if an older host returns 404.
     */
    suspend fun rotateE2EKey(profile: String): Boolean = false

    /** Alias for [rotateE2EKey]. */
    suspend fun rotateE2EKeys(profile: String): Boolean = rotateE2EKey(profile)

    /**
     * Marks [gatewayId] as the main gateway for [profile] via
     * `POST /api/plugins/conduit_push/pair/main`. Returns `false` if unsupported (404).
     */
    suspend fun setMainGateway(profile: String, gatewayId: String, installationId: String? = null): Boolean = false

    /**
     * Removes [gatewayId] from [profile] via
     * `POST /api/plugins/conduit_push/pair/remove`. Returns `false` if unsupported (404).
     */
    suspend fun removePairing(profile: String, gatewayId: String, installationId: String? = null): Boolean = false

    /** Alias for [removePairing]. */
    suspend fun removeGatewayPairing(profile: String, gatewayId: String, installationId: String? = null): Boolean =
        removePairing(profile, gatewayId, installationId)

    /**
     * Fetches pending approvals and questions from
     * `GET /api/plugins/conduit_push/waiting`, degrading gracefully on 404.
     */
    suspend fun fetchWaiting(profile: String): WaitingSnapshot =
        WaitingSnapshot(waitingCount = 0, questionsCount = 0, supported = false)
}
