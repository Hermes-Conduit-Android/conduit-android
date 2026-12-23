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
 * This phone's own Firebase project, entered at runtime. It is used instead
 * of the `google-services.json` baked into the build, when there is one (see
 * `app/build.gradle.kts`).
 *
 * This exists for a single phone: its owner brings their own project's
 * values (from their own `google-services.json`) and pastes or types them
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
 * The one place the default [FirebaseApp] comes into being. The manifest
 * removes Firebase's own `FirebaseInitProvider`, which would start the
 * build's `google-services.json` before this phone's stored config is read.
 *
 * A valid config stored on this phone wins over the build's own, and
 * clearing it goes back to the build's. With neither there is nothing to
 * initialize and every caller keeps its absent-Firebase behavior.
 *
 * Nothing here logs: a [Throwable] from Firebase is swallowed because its
 * message is no place for configuration values, and every caller already
 * has a plain unavailable path.
 */
object FirebaseRuntime {

    /**
     * Availability from the two facts alone, pure so the token and the
     * settings screen agree without initializing anything: a config baked
     * into this build, or a valid one stored on this phone.
     */
    fun isAvailable(bakedDefaultPresent: Boolean, storedConfig: FirebaseRuntimeConfig?): Boolean =
        bakedDefaultPresent || storedConfig?.normalized()?.isValid() == true

    /** Whether Firebase is available for [storedConfig] on this device. */
    fun isAvailable(context: Context, storedConfig: FirebaseRuntimeConfig?): Boolean =
        isAvailable(bakedOptions(context) != null, storedConfig)

    /** The `google-services.json` baked into this build, or null when it has none. */
    private fun bakedOptions(context: Context): FirebaseOptions? =
        runCatching { FirebaseOptions.fromResource(context) }.getOrNull()

    /**
     * The default [FirebaseApp] for a valid [storedConfig], else for the
     * build's own config, else null. An app running on other options is
     * deleted first, so an edit in Settings takes effect without a restart.
     * Never throws and never logs a configuration value.
     */
    @Synchronized
    fun ensureInitialized(context: Context, storedConfig: FirebaseRuntimeConfig?): FirebaseApp? {
        return try {
            val desired = storedConfig?.takeIf { it.isValid() }?.toFirebaseOptions() ?: bakedOptions(context)
            val existing = FirebaseApp.getApps(context).firstOrNull { it.name == FirebaseApp.DEFAULT_APP_NAME }
            if (existing?.options == desired) return existing
            existing?.delete()
            desired?.let { FirebaseApp.initializeApp(context.applicationContext, it) }
        } catch (t: Throwable) {
            null
        }
    }
}
