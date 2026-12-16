package app.conduit.android.push

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * This phone's own Firebase project, entered at runtime to enable FCM on
 * builds without a `google-services.json`, or to override a build's optional
 * baked-in `google-services.json` (see `app/build.gradle.kts`).
 *
 * This exists for a single phone: its owner brings their own project's
 * values (from their own `google-services.json`) and pastes or imports them
 * into Settings > Notifications on that phone alone.
 *
 * These values identify a Firebase project to Google's servers. They are
 * kept only in the encrypted push store (see [PushStore]), never logged,
 * and never committed anywhere: tests use obviously synthetic fakes only.
 */
data class FirebaseRuntimeConfig(
    val apiKey: String,
    val projectId: String,
    /** The project's sender number (`project_info.project_number`). */
    val gcmSenderId: String,
    /** The Android app's id (`client_info.mobilesdk_app_id`). */
    val applicationId: String,
    val storageBucket: String? = null,
) {
    /** This config with every field trimmed and an empty bucket dropped. */
    fun normalized(): FirebaseRuntimeConfig = copy(
        apiKey = apiKey.trim(),
        projectId = projectId.trim(),
        gcmSenderId = gcmSenderId.trim(),
        applicationId = applicationId.trim(),
        storageBucket = storageBucket?.trim()?.takeIf { it.isNotEmpty() },
    )

    /**
     * Whether every required field is present and plausibly entered. The
     * required fields hold no whitespace: a value with a space in it is a
     * paste that went wrong, not a Firebase value.
     */
    fun isValid(): Boolean {
        val config = normalized()
        fun present(value: String): Boolean = value.isNotEmpty() && value.none { it.isWhitespace() }
        return present(config.apiKey) &&
            present(config.projectId) &&
            present(config.gcmSenderId) &&
            present(config.applicationId) &&
            (config.storageBucket == null || present(config.storageBucket))
    }

    /** The [FirebaseOptions] for this config. Building them initializes nothing. */
    fun toFirebaseOptions(): FirebaseOptions {
        val config = normalized()
        return FirebaseOptions.Builder()
            .setApiKey(config.apiKey)
            .setProjectId(config.projectId)
            .setGcmSenderId(config.gcmSenderId)
            .setApplicationId(config.applicationId)
            .apply { config.storageBucket?.let { setStorageBucket(it) } }
            .build()
    }
}

/**
 * A stored [FirebaseRuntimeConfig] as JSON, the API key included: the push
 * store encrypts it, exactly as it stores a relay registration's credential.
 */
internal fun firebaseRuntimeConfigToJson(config: FirebaseRuntimeConfig): JsonObject {
    val normalized = config.normalized()
    return buildJsonObject {
        put("api_key", normalized.apiKey)
        put("project_id", normalized.projectId)
        put("gcm_sender_id", normalized.gcmSenderId)
        put("application_id", normalized.applicationId)
        normalized.storageBucket?.let { put("storage_bucket", it) }
    }
}

/** A stored runtime config, or null when it is missing a required field. */
internal fun firebaseRuntimeConfigFromJson(value: JsonObject?): FirebaseRuntimeConfig? {
    if (value == null) return null
    fun string(key: String): String? =
        (value[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    return FirebaseRuntimeConfig(
        apiKey = string("api_key") ?: return null,
        projectId = string("project_id") ?: return null,
        gcmSenderId = string("gcm_sender_id") ?: return null,
        applicationId = string("application_id") ?: return null,
        storageBucket = string("storage_bucket"),
    ).normalized().takeIf { it.isValid() }
}

/** Why a pasted `google-services.json` was turned away; nothing was stored. */
sealed interface FirebaseRuntimeConfigParseResult {
    data class Success(val config: FirebaseRuntimeConfig) : FirebaseRuntimeConfigParseResult

    data class Failure(val reason: FailureReason) : FirebaseRuntimeConfigParseResult

    enum class FailureReason {
        /** The pasted text is not a JSON object. */
        MALFORMED_JSON,

        /** No `client` entry is for this app's package. */
        NO_MATCHING_CLIENT,

        /** The matching entry (or `project_info`) lacks a required field. */
        MISSING_FIELD,
    }
}

/**
 * Reads a `google-services.json` the way the google-services Gradle plugin
 * would for a build with this app's package: `project_info` for the
 * project, and the `client` whose `android_client_info.package_name` is
 * [expectedPackageName] for the app id and API key. Pure, so the pasting
 * in Settings and the tests run the same code.
 */
object FirebaseRuntimeConfigParser {

    fun parse(jsonText: String, expectedPackageName: String): FirebaseRuntimeConfigParseResult {
        val root = try {
            Json.parseToJsonElement(jsonText.trim { it.isWhitespace() || it == '\uFEFF' }) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return FirebaseRuntimeConfigParseResult.Failure(
            FirebaseRuntimeConfigParseResult.FailureReason.MALFORMED_JSON,
        )

        val clients = root["client"] as? JsonArray
        val matched = clients?.firstOrNull { client ->
            val info = (client as? JsonObject)?.get("client_info") as? JsonObject
            val androidInfo = info?.get("android_client_info") as? JsonObject
            androidInfo?.stringField("package_name") == expectedPackageName.trim()
        } as? JsonObject ?: return FirebaseRuntimeConfigParseResult.Failure(
            FirebaseRuntimeConfigParseResult.FailureReason.NO_MATCHING_CLIENT,
        )

        val projectInfo = root["project_info"] as? JsonObject
        val clientInfo = matched["client_info"] as? JsonObject
        val apiKey = ((matched["api_key"] as? JsonArray)?.firstOrNull() as? JsonObject)
            ?.stringField("current_key")
        val config = FirebaseRuntimeConfig(
            apiKey = apiKey.orEmpty(),
            projectId = projectInfo?.stringField("project_id").orEmpty(),
            gcmSenderId = projectInfo?.stringField("project_number").orEmpty(),
            applicationId = clientInfo?.stringField("mobilesdk_app_id").orEmpty(),
            storageBucket = projectInfo?.stringField("storage_bucket"),
        ).normalized()
        return if (config.isValid()) {
            FirebaseRuntimeConfigParseResult.Success(config)
        } else {
            FirebaseRuntimeConfigParseResult.Failure(
                FirebaseRuntimeConfigParseResult.FailureReason.MISSING_FIELD,
            )
        }
    }

    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
}

/**
 * The one place a [FirebaseApp] comes into being.
 *
 * Because `FirebaseInitProvider` is removed in `AndroidManifest.xml`,
 * [FirebaseRuntime] manages the `[DEFAULT]` [FirebaseApp] lifecycle from two
 * sources: an explicit per-phone runtime config saved in [PushStore], and
 * the build's baked-in `google-services.json` resources read lazily via
 * [FirebaseOptions.fromResource].
 *
 * A valid stored runtime config overrides any baked-in config so power users
 * running their own FCM relay can replace a baked Firebase project without a
 * custom build; clearing the stored runtime config falls back to the baked-in
 * config (or leaves Firebase uninitialized when the build has none).
 *
 * Nothing here logs: a [Throwable] from Firebase is swallowed because its
 * message is no place for configuration values, and every caller already
 * has a plain unavailable path.
 */
object FirebaseRuntime {

    /** The config the currently initialized `[DEFAULT]` app was built from, if any. */
    @Volatile
    private var activeConfig: FirebaseRuntimeConfig? = null

    /**
     * Reads the build's baked-in `google-services.json` string resources via
     * [FirebaseOptions.fromResource], or null when this build has none.
     * Pure and never initializes Firebase.
     */
    fun bakedConfig(context: Context): FirebaseRuntimeConfig? = try {
        val options = FirebaseOptions.fromResource(context)
        if (options == null) {
            null
        } else {
            FirebaseRuntimeConfig(
                apiKey = options.apiKey.orEmpty(),
                projectId = options.projectId.orEmpty(),
                gcmSenderId = options.gcmSenderId.orEmpty(),
                applicationId = options.applicationId.orEmpty(),
                storageBucket = options.storageBucket,
            ).normalized().takeIf { it.isValid() }
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * Effective Firebase config: a valid user-stored [storedConfig] takes
     * precedence over a valid [bakedConfig], else null.
     */
    fun effectiveConfig(
        bakedConfig: FirebaseRuntimeConfig?,
        storedConfig: FirebaseRuntimeConfig?,
    ): FirebaseRuntimeConfig? =
        storedConfig?.normalized()?.takeIf { it.isValid() }
            ?: bakedConfig?.normalized()?.takeIf { it.isValid() }

    /**
     * Availability from the two facts alone, pure so the token and the
     * settings screen agree without initializing anything: a baked-in
     * default config, or a valid config stored on this phone.
     */
    fun isAvailable(bakedDefaultPresent: Boolean, storedConfig: FirebaseRuntimeConfig?): Boolean =
        bakedDefaultPresent || storedConfig?.normalized()?.isValid() == true

    /**
     * The default [FirebaseApp] matching [effectiveConfig] ([storedConfig]
     * overriding [bakedConfig]), replacing an existing `[DEFAULT]` app when the
     * effective config changed or deleting it when neither config is present.
     * Never throws and never logs a configuration value.
     */
    @Synchronized
    fun ensureInitialized(
        context: Context,
        storedConfig: FirebaseRuntimeConfig?,
        bakedConfig: FirebaseRuntimeConfig? = bakedConfig(context),
    ): FirebaseApp? {
        return try {
            val desired = effectiveConfig(bakedConfig, storedConfig)
            val existing = FirebaseApp.getApps(context)
                .firstOrNull { it.name == FirebaseApp.DEFAULT_APP_NAME }
            if (desired == null) {
                existing?.delete()
                activeConfig = null
                return null
            }
            if (existing != null && desired == activeConfig) return existing
            existing?.delete()
            activeConfig = null
            FirebaseApp.initializeApp(context.applicationContext, desired.toFirebaseOptions()).also {
                activeConfig = desired
            }
        } catch (_: Throwable) {
            null
        }
    }
}
