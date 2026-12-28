package app.conduit.android.push

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import app.conduit.android.data.openOrReset
import app.conduit.android.data.tr
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap

/**
 * Which notifications the app icon badge counts (iOS `AppIconBadge.Mode`):
 * unread chats + waits (`Chats`), only waits needing you (`NeedsYou`), or `Off`.
 */
enum class NotificationBadgeMode(val key: String, private val titleEn: String, private val captionEn: String) {
    Chats("chats", "Chats & waits", "Counts unread chats alongside approvals and questions waiting on you."),
    NeedsYou("needs_you", "Needs you only", "Counts only approvals and questions waiting on you."),
    Off("off", "Off", "Hides the notification badge count."),
    ;

    val title: String get() = tr(titleEn)
    val caption: String get() = tr(captionEn)

    companion object {
        fun fromKey(key: String?): NotificationBadgeMode =
            entries.firstOrNull { it.key.equals(key?.trim(), ignoreCase = true) } ?: Chats
    }
}

/**
 * What the relay is told to send, the Android port of iOS
 * `ConduitNotificationPreferences`. Key names are the relay's own
 * (`relay/src/store.mjs` `defaultPreferences`); a relay fills any key this
 * app leaves out with its default. Honored across Direct, UnifiedPush, and FCM.
 */
data class NotificationPreferences(
    val enabled: Boolean = true,
    val approvalNeeded: Boolean = true,
    val inputNeeded: Boolean = true,
    val responseReady: Boolean = true,
    val turnFailed: Boolean = true,
    val backgroundTaskFinished: Boolean = true,
    val completionSound: Boolean = true,
    val attentionSound: Boolean = true,
    val showPreviews: Boolean = false,
    /** The chat's title and the profile without the reply's words (#1415); on for a new registration. */
    val showChatNames: Boolean = true,
    val decisionCards: Boolean = true,
    val roomInvite: Boolean = true,
    val pulse: Boolean = true,
    val feedReport: Boolean = true,
    val phoneChanges: Boolean = true,
    val calls: Boolean = true,
) {
    /** Whether notifications of [type] should be delivered under these preferences. */
    fun allows(type: String?): Boolean {
        if (!enabled) return false
        val normalized = type?.trim()?.lowercase().orEmpty()
        if (normalized.isEmpty()) return true
        return when {
            normalized == "approval.needed" -> approvalNeeded
            normalized == "input.needed" -> inputNeeded
            normalized == "response.ready" -> responseReady
            normalized == "turn.failed" -> turnFailed
            normalized == "background_task.finished" -> backgroundTaskFinished
            normalized == "room.invite" -> roomInvite
            normalized == "feed.report" -> feedReport
            normalized == "phone.changes" || normalized.startsWith("phone.") -> phoneChanges
            normalized == "call.requested" -> calls
            normalized.startsWith("pulse.") -> pulse
            else -> true
        }
    }

    /** Returns a copy whose `showPreviews`/`showChatNames` flags match [detail]. */
    fun withDetail(detail: NotificationDetail): NotificationPreferences = copy(
        showPreviews = detail == NotificationDetail.Previews,
        showChatNames = detail != NotificationDetail.Generic,
    )

    fun toJson(): JsonObject = buildJsonObject {
        put("enabled", enabled)
        put("approval_needed", approvalNeeded)
        put("input_needed", inputNeeded)
        put("response_ready", responseReady)
        put("turn_failed", turnFailed)
        put("background_task_finished", backgroundTaskFinished)
        put("completion_sound", completionSound)
        put("attention_sound", attentionSound)
        put("show_previews", showPreviews)
        put("show_chat_names", showChatNames)
        put("decision_cards", decisionCards)
        put("room_invite", roomInvite)
        put("pulse", pulse)
        put("feed_report", feedReport)
        put("phone_changes", phoneChanges)
        put("call_requested", calls)
    }

    companion object {
        /** [stored] with any missing key at its default, as iOS tolerates an older saved registration. */
        fun fromJson(stored: JsonObject?): NotificationPreferences {
            val defaults = NotificationPreferences()
            if (stored == null) return defaults
            fun bool(key: String, fallback: Boolean): Boolean =
                (stored[key] as? JsonPrimitive)?.booleanOrNull ?: fallback
            return NotificationPreferences(
                enabled = bool("enabled", defaults.enabled),
                approvalNeeded = bool("approval_needed", defaults.approvalNeeded),
                inputNeeded = bool("input_needed", defaults.inputNeeded),
                responseReady = bool("response_ready", defaults.responseReady),
                turnFailed = bool("turn_failed", defaults.turnFailed),
                backgroundTaskFinished = bool("background_task_finished", defaults.backgroundTaskFinished),
                completionSound = bool("completion_sound", defaults.completionSound),
                attentionSound = bool("attention_sound", defaults.attentionSound),
                showPreviews = bool("show_previews", defaults.showPreviews),
                showChatNames = bool("show_chat_names", defaults.showChatNames),
                decisionCards = bool("decision_cards", defaults.decisionCards),
                roomInvite = bool("room_invite", defaults.roomInvite),
                pulse = bool("pulse", defaults.pulse),
                feedReport = bool("feed_report", defaults.feedReport),
                phoneChanges = bool("phone_changes", defaults.phoneChanges),
                calls = (stored["call_requested"] as? JsonPrimitive)?.booleanOrNull ?: bool("calls", defaults.calls),
            )
        }
    }
}

/**
 * This phone's relay registration (iOS `StoredRegistration`): the credential
 * the relay issued, which pairing it belongs to, and the preferences it was
 * registered with. Its `credential` is a secret: it is only ever stored
 * encrypted.
 */
data class RelayRegistration(
    val relayUrl: String,
    val installationId: String,
    val credential: String,
    val deviceToken: String?,
    val preferences: NotificationPreferences,
)

/**
 * Persistence for the push pairing: the configured relay, the relay
 * registration, the pairing keys, and the small facts the trust rule needs.
 *
 * The encrypted implementation mirrors `data/EncryptedCredentialStore`: a
 * Keystore-backed `EncryptedSharedPreferences`, no plaintext on disk.
 */
interface PushStore {
    /** The relay chosen in Settings, empty until one is set. */
    var relayUrl: String

    /** The relay registration, or null when notifications are off. */
    var registration: RelayRegistration?

    /** Whether this phone ever stored a pairing key (iOS `keysProvisioned`). */
    var keysProvisioned: Boolean

    /** The keyless pairings plaintext may still come from; frozen at the first key. */
    var knownGatewayIds: Set<String>

    /** User-chosen push delivery transport (`auto`, `direct`, `unified_push`, `fcm`). */
    var transportPreference: PushTransportPreference

    /** Selected UnifiedPush distributor package name (e.g., ntfy, NextPush, Sunup), or null. */
    var unifiedPushDistributor: String?

    /** Current UnifiedPush push endpoint URL issued by the distributor, or null. */
    var unifiedPushEndpoint: String?

    /** Connector registration token used to authenticate UnifiedPush distributor broadcasts. */
    var unifiedPushToken: String?

    /** Receiver P-256 + auth keypair for RFC 8291 (`aes128gcm`) UnifiedPush payloads. */
    var unifiedPushWebPushKeys: WebPushKeyPair?

    /** Whether Direct Connection host polling is enabled. */
    var directEnabled: Boolean

    /** Epoch millis of the last manual or automatic E2E key rotation, or null if never rotated. */
    var e2eRotatedAtMs: Long?

    /** Whether this device is currently marked as the main gateway on the paired profile. */
    var isMainGateway: Boolean

    /** Bounded ordered list of Direct Connection item IDs already notified. */
    var directPollMemory: List<String>

    /**
     * Persisted Direct Connection watermarks (host epoch seconds) keyed by
     * namespaced scope/profile (`""` for legacy replies, `"wait:"` for
     * `/waiting?after=`, `"ring:"` for `/calls/rings`).
     */
    var directReplyCursors: Map<String, Double>

    /** Persisted host profile roster so background sweeps cover every bot even when WS is closed. */
    var directKnownProfiles: List<String>

    /** Persisted dashboard-scoped `profile -> displayName` mapping so Direct alerts name each bot cleanly. */
    var directProfileNames: Map<String, String>

    /** Persisted dashboard-scoped `profile -> canonicalBotChatIds` (comma-separated) for legacy Bot Chat detection. */
    var directCanonicalBotChats: Map<String, String>

    /** Persisted dashboard-scoped Pulse home chat IDs so cold wakes never leak Pulse's hidden home chat. */
    var directPulseHomeChats: Map<String, String>

    /** Lock-screen notification detail preference (persisted even in Direct/UnifiedPush mode). */
    var notificationDetail: NotificationDetail

    /** Per-type notification preferences honored across Direct, UnifiedPush, and FCM. */
    var notificationPreferences: NotificationPreferences

    /** App icon badge counting mode (Chats & waits / Needs you only / Off). */
    var badgeMode: NotificationBadgeMode

    /**
     * Whether Direct Connection runs the persistent live background service
     * (`DirectNotificationService`) for instant delivery of replies, approvals,
     * calls, and Pulse alerts; when false, falls back to 15-min [DirectPushJobService].
     */
    var liveBackgroundEnabled: Boolean

    /** Whether ongoing turn-progress notifications show while Hermes works on a sent turn. */
    var liveTurnProgressEnabled: Boolean

    /**
     * This phone's own runtime Firebase configuration (Settings >
     * Notifications > Advanced), or null when none is stored. Encrypted
     * like every other value here: its API key is only ever stored sealed.
     */
    var firebaseRuntimeConfig: FirebaseRuntimeConfig?

    fun keyRecords(): List<NotificationE2E.KeyRecord>

    fun saveKey(record: NotificationE2E.KeyRecord)

    fun removeKey(kid: String)

    /**
     * The UUID that names [baseUrl]'s dashboard on the relay (iOS
     * `SavedDashboard.id`), made with [make] and kept the first time so every
     * later pairing of that dashboard is stamped with the same id.
     */
    fun dashboardId(baseUrl: String, make: () -> String): String
}

/** Non-persistent store, used by tests. */
class InMemoryPushStore : PushStore {
    @Volatile override var relayUrl: String = ""
    @Volatile override var registration: RelayRegistration? = null
    @Volatile override var keysProvisioned: Boolean = false
    @Volatile override var knownGatewayIds: Set<String> = emptySet()
    @Volatile override var transportPreference: PushTransportPreference = PushTransportPreference.AUTO
    @Volatile override var unifiedPushDistributor: String? = null
    @Volatile override var unifiedPushEndpoint: String? = null
    @Volatile override var unifiedPushToken: String? = null
    @Volatile override var unifiedPushWebPushKeys: WebPushKeyPair? = null
    @Volatile override var directEnabled: Boolean = false
    @Volatile override var e2eRotatedAtMs: Long? = null
    @Volatile override var isMainGateway: Boolean = false
    @Volatile override var directPollMemory: List<String> = emptyList()
    @Volatile override var directReplyCursors: Map<String, Double> = emptyMap()
    @Volatile override var directKnownProfiles: List<String> = emptyList()
    @Volatile override var directProfileNames: Map<String, String> = emptyMap()
    @Volatile override var directCanonicalBotChats: Map<String, String> = emptyMap()
    @Volatile override var directPulseHomeChats: Map<String, String> = emptyMap()
    @Volatile override var notificationDetail: NotificationDetail = NotificationDetail.ChatNames
    @Volatile override var notificationPreferences: NotificationPreferences = NotificationPreferences()
    @Volatile override var badgeMode: NotificationBadgeMode = NotificationBadgeMode.Chats
    @Volatile override var liveBackgroundEnabled: Boolean = true
    @Volatile override var liveTurnProgressEnabled: Boolean = true
    @Volatile override var firebaseRuntimeConfig: FirebaseRuntimeConfig? = null

    private val keys = ConcurrentHashMap<String, NotificationE2E.KeyRecord>()
    private val dashboards = ConcurrentHashMap<String, String>()

    override fun keyRecords(): List<NotificationE2E.KeyRecord> = keys.values.toList()

    override fun saveKey(record: NotificationE2E.KeyRecord) {
        keys[record.kid] = record
    }

    override fun removeKey(kid: String) {
        keys.remove(kid)
    }

    override fun dashboardId(baseUrl: String, make: () -> String): String =
        dashboards.computeIfAbsent(baseUrl) { make() }
}

/**
 * [PushStore] backed by `androidx.security.crypto` EncryptedSharedPreferences,
 * with its own master key alias so wiping this store never touches the saved
 * sign-in in `conduit_credentials`.
 */
class EncryptedPushStore(context: Context) : PushStore {

    private val prefs = openOrReset(
        open = { open(context) },
        reset = {
            // The Keystore key backing this store is gone or unusable (a
            // backup restored the file without it): nothing here can be read
            // again, so start over rather than crash.
            context.deleteSharedPreferences(PREFS_NAME)
            deleteMasterKey()
        },
    )

    private fun open(context: Context): SharedPreferences {
        val prefs = EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            MasterKey.Builder(context, MASTER_KEY_ALIAS)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
        prefs.all
        return prefs
    }

    private fun deleteMasterKey() {
        try {
            KeyStore.getInstance(ANDROID_KEY_STORE).apply {
                load(null)
                deleteEntry(MASTER_KEY_ALIAS)
            }
        } catch (e: GeneralSecurityException) {
            // Nothing to delete; the store is already gone.
        } catch (e: java.io.IOException) {
            // Same.
        }
    }

    override var relayUrl: String
        get() = prefs.getString(KEY_RELAY_URL, null).orEmpty()
        set(value) {
            prefs.edit { putString(KEY_RELAY_URL, value) }
        }

    @get:Synchronized
    @set:Synchronized
    override var registration: RelayRegistration?
        get() = prefs.getString(KEY_REGISTRATION, null)?.let { stored ->
            try {
                registrationFromJson(Json.parseToJsonElement(stored) as? JsonObject)
            } catch (e: IllegalArgumentException) {
                null
            }
        }
        set(value) {
            prefs.edit {
                if (value == null) remove(KEY_REGISTRATION)
                else putString(KEY_REGISTRATION, registrationToJson(value).toString())
            }
        }

    override var keysProvisioned: Boolean
        get() = prefs.getBoolean(KEY_KEYS_PROVISIONED, false)
        set(value) {
            prefs.edit { putBoolean(KEY_KEYS_PROVISIONED, value) }
        }

    override var knownGatewayIds: Set<String>
        get() = prefs.getStringSet(KEY_KNOWN_GATEWAYS, null)?.toSet() ?: emptySet()
        set(value) {
            prefs.edit { putStringSet(KEY_KNOWN_GATEWAYS, value) }
        }

    override var transportPreference: PushTransportPreference
        get() = PushTransportPreference.fromKey(prefs.getString(KEY_TRANSPORT_PREFERENCE, null))
        set(value) {
            prefs.edit { putString(KEY_TRANSPORT_PREFERENCE, value.key) }
        }

    override var unifiedPushDistributor: String?
        get() = prefs.getString(KEY_UP_DISTRIBUTOR, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit {
                if (value.isNullOrBlank()) remove(KEY_UP_DISTRIBUTOR) else putString(KEY_UP_DISTRIBUTOR, value.trim())
            }
        }

    override var unifiedPushEndpoint: String?
        get() = prefs.getString(KEY_UP_ENDPOINT, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit {
                if (value.isNullOrBlank()) remove(KEY_UP_ENDPOINT) else putString(KEY_UP_ENDPOINT, value.trim())
            }
        }

    override var unifiedPushToken: String?
        get() = prefs.getString(KEY_UP_TOKEN, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit {
                if (value.isNullOrBlank()) remove(KEY_UP_TOKEN) else putString(KEY_UP_TOKEN, value.trim())
            }
        }

    @get:Synchronized
    @set:Synchronized
    override var unifiedPushWebPushKeys: WebPushKeyPair?
        get() = prefs.getString(KEY_UP_WEBPUSH_KEYS, null)?.let {
            runCatching { webPushKeyPairFromJson(Json.parseToJsonElement(it) as? JsonObject) }.getOrNull()
        }
        set(value) = prefs.edit {
            if (value == null) remove(KEY_UP_WEBPUSH_KEYS) else putString(KEY_UP_WEBPUSH_KEYS, webPushKeyPairToJson(value).toString())
        }

    override var directEnabled: Boolean
        get() = prefs.getBoolean(KEY_DIRECT_ENABLED, false)
        set(value) {
            prefs.edit { putBoolean(KEY_DIRECT_ENABLED, value) }
        }

    override var e2eRotatedAtMs: Long?
        get() = if (prefs.contains(KEY_E2E_ROTATED_AT_MS)) prefs.getLong(KEY_E2E_ROTATED_AT_MS, 0L).takeIf { it > 0L } else null
        set(value) {
            prefs.edit {
                if (value == null || value <= 0L) remove(KEY_E2E_ROTATED_AT_MS) else putLong(KEY_E2E_ROTATED_AT_MS, value)
            }
        }

    override var isMainGateway: Boolean
        get() = prefs.getBoolean(KEY_IS_MAIN_GATEWAY, false)
        set(value) {
            prefs.edit { putBoolean(KEY_IS_MAIN_GATEWAY, value) }
        }

    @get:Synchronized
    @set:Synchronized
    override var directPollMemory: List<String>
        get() = prefs.getString(KEY_DIRECT_POLL_MEMORY, null)
            ?.split('\n')
            ?.filter { it.isNotEmpty() }
            ?: emptyList()
        set(value) {
            prefs.edit {
                if (value.isEmpty()) remove(KEY_DIRECT_POLL_MEMORY)
                else putString(KEY_DIRECT_POLL_MEMORY, value.joinToString("\n"))
            }
        }

    @get:Synchronized
    @set:Synchronized
    override var directReplyCursors: Map<String, Double>
        get() = readJsonMap(KEY_DIRECT_REPLY_CURSORS) { p -> p.doubleOrNull?.takeIf { it.isFinite() && it >= 0.0 } }
        set(value) = writeJsonMap(
            KEY_DIRECT_REPLY_CURSORS,
            value.filter { (k, v) -> k.isNotBlank() && v.isFinite() && v >= 0.0 },
        ) { JsonPrimitive(it) }

    @get:Synchronized
    @set:Synchronized
    override var directKnownProfiles: List<String>
        get() = prefs.getString(KEY_DIRECT_KNOWN_PROFILES, null)
            ?.split('\n')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            ?: emptyList()
        set(value) {
            val clean = value.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_DIRECT_REPLY_CURSORS)
            prefs.edit {
                if (clean.isEmpty()) remove(KEY_DIRECT_KNOWN_PROFILES)
                else putString(KEY_DIRECT_KNOWN_PROFILES, clean.joinToString("\n"))
            }
        }

    @get:Synchronized
    @set:Synchronized
    override var directProfileNames: Map<String, String>
        get() = readStringMap(KEY_DIRECT_PROFILE_NAMES)
        set(value) = writeStringMap(KEY_DIRECT_PROFILE_NAMES, value)

    @get:Synchronized
    @set:Synchronized
    override var directCanonicalBotChats: Map<String, String>
        get() = readStringMap(KEY_DIRECT_BOT_CHATS)
        set(value) = writeStringMap(KEY_DIRECT_BOT_CHATS, value)

    @get:Synchronized
    @set:Synchronized
    override var directPulseHomeChats: Map<String, String>
        get() = readStringMap(KEY_DIRECT_PULSE_HOME_CHATS)
        set(value) = writeStringMap(KEY_DIRECT_PULSE_HOME_CHATS, value)

    override var notificationDetail: NotificationDetail
        get() {
            val stored = prefs.getString(KEY_NOTIFICATION_DETAIL, null)
            if (stored != null) {
                return NotificationDetail.entries.firstOrNull { it.name == stored } ?: NotificationDetail.ChatNames
            }
            val regPrefs = registration?.preferences ?: return NotificationDetail.ChatNames
            return when {
                regPrefs.showPreviews -> NotificationDetail.Previews
                regPrefs.showChatNames -> NotificationDetail.ChatNames
                else -> NotificationDetail.Generic
            }
        }
        set(value) {
            prefs.edit { putString(KEY_NOTIFICATION_DETAIL, value.name) }
        }

    @get:Synchronized
    @set:Synchronized
    override var notificationPreferences: NotificationPreferences
        get() {
            val stored = prefs.getString(KEY_NOTIFICATION_PREFS, null)
            if (stored != null) {
                val parsed = try {
                    Json.parseToJsonElement(stored) as? JsonObject
                } catch (_: IllegalArgumentException) {
                    null
                }
                if (parsed != null) return NotificationPreferences.fromJson(parsed)
            }
            val base = registration?.preferences ?: NotificationPreferences()
            return base.withDetail(notificationDetail)
        }
        set(value) {
            prefs.edit { putString(KEY_NOTIFICATION_PREFS, value.toJson().toString()) }
        }

    override var badgeMode: NotificationBadgeMode
        get() = NotificationBadgeMode.fromKey(prefs.getString(KEY_BADGE_MODE, null))
        set(value) {
            prefs.edit { putString(KEY_BADGE_MODE, value.key) }
        }

    override var liveBackgroundEnabled: Boolean
        get() = prefs.getBoolean(KEY_LIVE_BACKGROUND_ENABLED, true)
        set(value) {
            prefs.edit { putBoolean(KEY_LIVE_BACKGROUND_ENABLED, value) }
        }

    override var liveTurnProgressEnabled: Boolean
        get() = prefs.getBoolean(KEY_LIVE_TURN_PROGRESS_ENABLED, true)
        set(value) {
            prefs.edit { putBoolean(KEY_LIVE_TURN_PROGRESS_ENABLED, value) }
        }

    @get:Synchronized
    @set:Synchronized
    override var firebaseRuntimeConfig: FirebaseRuntimeConfig?
        get() = prefs.getString(KEY_FIREBASE_RUNTIME_CONFIG, null)?.let { stored ->
            try {
                firebaseRuntimeConfigFromJson(Json.parseToJsonElement(stored) as? JsonObject)
            } catch (e: IllegalArgumentException) {
                null
            }
        }
        set(value) {
            val clean = value?.normalized()?.takeIf { it.isValid() }
            prefs.edit {
                if (clean == null) remove(KEY_FIREBASE_RUNTIME_CONFIG)
                else putString(KEY_FIREBASE_RUNTIME_CONFIG, firebaseRuntimeConfigToJson(clean).toString())
            }
        }

    private fun <T> readJsonMap(key: String, parse: (JsonPrimitive) -> T?): Map<String, T> {
        val stored = prefs.getString(key, null) ?: return emptyMap()
        return try {
            val obj = Json.parseToJsonElement(stored) as? JsonObject ?: return emptyMap()
            obj.mapNotNull { (k, value) ->
                val parsed = (value as? JsonPrimitive)?.let(parse) ?: return@mapNotNull null
                k to parsed
            }.toMap()
        } catch (_: IllegalArgumentException) {
            emptyMap()
        }
    }

    private fun <T> writeJsonMap(key: String, value: Map<String, T>, encode: (T) -> JsonPrimitive) {
        val clean = value.entries
            .filter { (k, _) -> k.isNotBlank() }
            .toList()
            .takeLast(MAX_DIRECT_REPLY_CURSORS)
            .associate { it.key.trim() to encode(it.value) }
        prefs.edit {
            if (clean.isEmpty()) remove(key)
            else putString(key, JsonObject(clean).toString())
        }
    }

    private fun readStringMap(key: String): Map<String, String> =
        readJsonMap(key) { p -> p.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } }

    private fun writeStringMap(key: String, value: Map<String, String>) =
        writeJsonMap(key, value.filterValues { it.isNotBlank() }) { JsonPrimitive(it.trim()) }

    @Synchronized
    override fun keyRecords(): List<NotificationE2E.KeyRecord> =
        storedRecords().mapNotNull { recordFromJson(it) }

    @Synchronized
    override fun saveKey(record: NotificationE2E.KeyRecord) {
        val kept = storedRecords().filter { kidOf(it) != record.kid }
        write(kept + recordToJson(record))
    }

    @Synchronized
    override fun removeKey(kid: String) {
        write(storedRecords().filter { kidOf(it) != kid })
    }

    @Synchronized
    override fun dashboardId(baseUrl: String, make: () -> String): String {
        val ids = dashboardIds()
        ids[baseUrl]?.let { return it }
        val made = make()
        val updated = LinkedHashMap(ids).apply { put(baseUrl, made) }
        prefs.edit {
            putString(KEY_DASHBOARD_IDS, JsonObject(updated.mapValues { JsonPrimitive(it.value) }).toString())
        }
        return made
    }

    private fun storedRecords(): List<JsonObject> {
        val stored = prefs.getString(KEY_KEYS, null) ?: return emptyList()
        return try {
            (Json.parseToJsonElement(stored) as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
        } catch (e: IllegalArgumentException) {
            emptyList()
        }
    }

    private fun write(records: List<JsonObject>) {
        prefs.edit { putString(KEY_KEYS, JsonArray(records).toString()) }
    }

    private fun dashboardIds(): Map<String, String> {
        val stored = prefs.getString(KEY_DASHBOARD_IDS, null) ?: return emptyMap()
        return try {
            val obj = Json.parseToJsonElement(stored) as? JsonObject ?: return emptyMap()
            obj.mapNotNull { (key, value) -> (value as? JsonPrimitive)?.contentOrNull?.let { key to it } }.toMap()
        } catch (e: IllegalArgumentException) {
            emptyMap()
        }
    }

    companion object {
        private const val PREFS_NAME = "conduit_push"
        private const val MASTER_KEY_ALIAS = "conduit_push_master_key"
        private const val ANDROID_KEY_STORE = "AndroidKeyStore"
        private const val KEY_RELAY_URL = "relay_url"
        private const val KEY_REGISTRATION = "registration"
        private const val KEY_KEYS = "e2e_keys"
        private const val KEY_KEYS_PROVISIONED = "e2e_keys_provisioned"
        private const val KEY_KNOWN_GATEWAYS = "e2e_known_gateways"
        private const val KEY_DASHBOARD_IDS = "dashboard_ids"
        private const val KEY_TRANSPORT_PREFERENCE = "transport_preference"
        private const val KEY_UP_DISTRIBUTOR = "unified_push_distributor"
        private const val KEY_UP_ENDPOINT = "unified_push_endpoint"
        private const val KEY_UP_TOKEN = "unified_push_token"
        private const val KEY_UP_WEBPUSH_KEYS = "unified_push_webpush_keys"
        private const val KEY_DIRECT_ENABLED = "direct_enabled"
        private const val KEY_E2E_ROTATED_AT_MS = "e2e_rotated_at_ms"
        private const val KEY_IS_MAIN_GATEWAY = "is_main_gateway"
        private const val KEY_DIRECT_POLL_MEMORY = "direct_poll_memory"
        private const val KEY_DIRECT_REPLY_CURSORS = "direct_reply_cursors"
        private const val KEY_DIRECT_KNOWN_PROFILES = "direct_known_profiles"
        private const val KEY_DIRECT_PROFILE_NAMES = "direct_profile_names"
        private const val KEY_DIRECT_BOT_CHATS = "direct_canonical_bot_chats"
        private const val KEY_DIRECT_PULSE_HOME_CHATS = "direct_pulse_home_chats"
        private const val KEY_NOTIFICATION_DETAIL = "notification_detail"
        private const val KEY_NOTIFICATION_PREFS = "notification_preferences"
        private const val KEY_BADGE_MODE = "notification_badge_mode"
        private const val KEY_LIVE_BACKGROUND_ENABLED = "live_background_enabled"
        private const val KEY_LIVE_TURN_PROGRESS_ENABLED = "live_turn_progress_enabled"
        private const val KEY_FIREBASE_RUNTIME_CONFIG = "firebase_runtime_config"
        /** A bot has up to four cursors on each dashboard; one without a cursor misses what came while the app was closed. */
        private const val MAX_DIRECT_REPLY_CURSORS = 1024
    }
}

/** A registration as JSON, the secret included: the store encrypts it. */
internal fun registrationToJson(registration: RelayRegistration): JsonObject = buildJsonObject {
    put("relay_url", registration.relayUrl)
    put("installation_id", registration.installationId)
    put("credential", registration.credential)
    registration.deviceToken?.let { put("device_token", it) }
    put("preferences", registration.preferences.toJson())
}

/** A stored registration, or null when it is missing the credential or its pairing. */
internal fun registrationFromJson(value: JsonObject?): RelayRegistration? {
    if (value == null) return null
    fun string(key: String): String? = (value[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
    return RelayRegistration(
        relayUrl = string("relay_url") ?: return null,
        installationId = string("installation_id") ?: return null,
        credential = string("credential") ?: return null,
        deviceToken = string("device_token"),
        preferences = NotificationPreferences.fromJson(value["preferences"] as? JsonObject),
    )
}

/** A pairing key as JSON; the secret is base64url, as the protocol writes it. */
internal fun recordToJson(record: NotificationE2E.KeyRecord): JsonObject = buildJsonObject {
    put("kid", record.kid)
    put("secret", NotificationE2E.base64Url(record.secret))
    put("installation_id", record.installationId)
    put("gateway_id", record.gatewayId)
    record.dashboardId?.let { put("dashboard_id", it) }
    record.profile?.let { put("profile", it) }
    put("created_at", record.createdAt)
    record.retiredAt?.let { put("retired_at", it) }
}

/** A stored key, or null when this build can't read it. */
internal fun recordFromJson(value: JsonObject?): NotificationE2E.KeyRecord? {
    if (value == null) return null
    fun string(key: String): String? = (value[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
    fun long(key: String): Long? = (value[key] as? JsonPrimitive)?.longOrNull
    return NotificationE2E.KeyRecord(
        kid = string("kid") ?: return null,
        secret = string("secret")?.let { NotificationE2E.base64UrlDecoded(it) } ?: return null,
        installationId = string("installation_id") ?: return null,
        gatewayId = string("gateway_id") ?: return null,
        dashboardId = string("dashboard_id"),
        profile = string("profile"),
        createdAt = long("created_at") ?: return null,
        retiredAt = long("retired_at"),
    )
}

internal fun kidOf(value: JsonObject): String? = (value["kid"] as? JsonPrimitive)?.contentOrNull

internal fun webPushKeyPairToJson(keys: WebPushKeyPair): JsonObject = buildJsonObject {
    put("private_key", keys.privateKey)
    put("p256dh", keys.p256dh)
    put("auth", keys.auth)
}

internal fun webPushKeyPairFromJson(value: JsonObject?): WebPushKeyPair? {
    fun field(key: String) = (value?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
    return WebPushKeyPair(
        privateKey = field("private_key") ?: return null,
        p256dh = field("p256dh") ?: return null,
        auth = field("auth") ?: return null,
    ).takeIf(WebPushCrypto::isValidKeyPair)
}

/**
 * The sealed messages already seen, so a redelivered push shows generic text
 * once and never routes twice (iOS `E2ESeenStore`). Android has no extension
 * process to share it with, so one file is enough.
 */
interface SeenStore {
    /** Records [key] in [namespace]; false when it was already there (a replay). */
    fun insert(key: String, namespace: String, now: Long = System.currentTimeMillis()): Boolean
}

/** Twice the freshness window, as iOS keeps the delivered-push record. */
private const val SEEN_RETENTION_MS = 2 * NotificationE2E.maxAgeMs

/** Non-persistent [SeenStore], used by tests. */
class MemorySeenStore : SeenStore {
    private val entries = ConcurrentHashMap<String, Long>()

    @Synchronized
    override fun insert(key: String, namespace: String, now: Long): Boolean {
        val entry = "$namespace:$key"
        val cutoff = now - SEEN_RETENTION_MS
        entries.entries.removeAll { it.value < cutoff }
        return entries.putIfAbsent(entry, now) == null
    }
}

/**
 * [SeenStore] kept in a JSON file, like iOS's. Entries older than the
 * freshness window are pruned: the envelope check already rejects anything
 * that old.
 */
class FileSeenStore(private val file: File) : SeenStore {

    @Synchronized
    override fun insert(key: String, namespace: String, now: Long): Boolean {
        val entries = load()
        val entry = "$namespace:$key"
        val cutoff = now - SEEN_RETENTION_MS
        entries.entries.removeAll { it.value < cutoff }
        if (entries.containsKey(entry)) return false
        entries[entry] = now
        if (entries.size > MAX_ENTRIES) {
            entries.entries.sortedBy { it.value }.take(entries.size - MAX_ENTRIES).forEach { entries.remove(it.key) }
        }
        store(entries)
        return true
    }

    private fun load(): MutableMap<String, Long> {
        if (!file.exists()) return mutableMapOf()
        return try {
            val obj = Json.parseToJsonElement(file.readText()) as? JsonObject ?: return mutableMapOf()
            obj.mapNotNull { (key, value) -> (value as? JsonPrimitive)?.longOrNull?.let { key to it } }
                .toMap().toMutableMap()
        } catch (e: IllegalArgumentException) {
            mutableMapOf()
        } catch (e: java.io.IOException) {
            mutableMapOf()
        }
    }

    private fun store(entries: Map<String, Long>) {
        try {
            val json = JsonObject(entries.mapValues { JsonPrimitive(it.value) }).toString()
            val temporary = File(file.parentFile, "${file.name}.tmp")
            temporary.writeText(json)
            if (!temporary.renameTo(file)) {
                file.writeText(json)
                temporary.delete()
            }
        } catch (e: java.io.IOException) {
            Log.w("ConduitPush", "couldn't keep the delivered-push record", e)
        }
    }

    companion object {
        private const val MAX_ENTRIES = 4096
    }
}
