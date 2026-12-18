package app.conduit.android.data

import app.conduit.android.net.DashboardHttp
import app.conduit.android.net.DashboardHttpException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException

/** Key rotation order stored under `credential_pool_strategies.<provider>` (iOS `KeyOrder`). */
enum class KeyOrder(val wire: String, private val titleEn: String) {
    FILL_FIRST("fill_first", "First key until it runs out"),
    ROUND_ROBIN("round_robin", "Take turns"),
    RANDOM("random", "Random"),
    LEAST_USED("least_used", "Least used first");

    val title: String get() = tr(titleEn)

    companion object {
        fun fromWire(value: String?): KeyOrder? =
            entries.firstOrNull { it.wire == value?.trim()?.lowercase() }

        /** The config key for [provider]; null when the provider is blank or contains a dot. */
        fun settingKey(provider: String): String? =
            if (provider.isBlank() || '.' in provider) null else "credential_pool_strategies.$provider"
    }
}

/** The answer of `POST /api/providers/validate` (iOS `ProviderCheck`). */
data class ProviderCheck(val ok: Boolean, val reachable: Boolean, val message: String) {
    /** A failed check against a server that answered blocks saving; unreachable hosts do not. */
    val blocksSave: Boolean get() = !ok && reachable
}

/** A started OAuth device-code sign-in (iOS `ProviderSignIn`). */
data class ProviderSignIn(
    val sessionId: String,
    val userCode: String,
    val verificationUrl: String?,
    val pollIntervalMs: Long,
)

enum class SignInOutcome { PENDING, APPROVED, DENIED, EXPIRED, CANCELLED, FAILED }

data class SignInPoll(val outcome: SignInOutcome, val errorMessage: String?)

/** A custom OpenAI-compatible endpoint draft (iOS `CustomEndpointDraft`). */
data class CustomEndpointDraft(
    val name: String,
    val baseURL: String,
    val apiKey: String = "",
    val apiMode: String = "",
    val model: String = "",
    val useAsDefault: Boolean = false,
    val discoverModels: Boolean = true,
) {
    fun toJsonBody(forCheck: Boolean): JsonObject = buildJsonObject {
        put("name", name)
        put("base_url", baseURL)
        put("model", model)
        put("api_mode", apiMode)
        if (apiKey.isNotBlank()) put("api_key", apiKey)
        if (forCheck) {
            put("discover_models", true)
        } else {
            put("make_default", useAsDefault)
        }
    }

    companion object {
        /** A slug for [forName] that avoids every id in [taken] (`custom:` / `endpoint:` stripped). */
        fun endpointID(forName: String, taken: Collection<String>): String {
            val slug = forName.lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .ifEmpty { "endpoint" }
            val used = taken.mapTo(mutableSetOf()) { entry ->
                val lower = entry.lowercase()
                when {
                    lower.startsWith("custom:") -> lower.removePrefix("custom:")
                    lower.startsWith("endpoint:") -> lower.removePrefix("endpoint:")
                    else -> lower
                }
            }
            if (slug !in used) return slug
            var n = 2
            while ("$slug-$n" in used) n++
            return "$slug-$n"
        }
    }
}

/**
 * A custom endpoint URL reduced to `scheme://host[:port]` for local provider
 * summaries; paths, queries, fragments and userinfo are dropped (iOS `keptAddress`).
 */
fun keptAddress(url: String): String {
    val trimmed = url.trim()
    val parsed = trimmed.toHttpUrlOrNull() ?: return trimmed
    if (parsed.host.isEmpty()) return trimmed
    val port = if (parsed.port != HttpUrl.defaultPort(parsed.scheme)) ":${parsed.port}" else ""
    return "${parsed.scheme}://${parsed.host}$port"
}

data class EnvProviderProfile(
    val provider: String,
    val providerLabel: String?,
    val url: String?,
    val primary: Boolean,
)

data class EnvEntry(
    val variable: String,
    val category: String?,
    val isSet: Boolean,
    val isPassword: Boolean,
    val provider: String?,
    val providerLabel: String?,
    val providerPrimary: Boolean,
    val url: String?,
    val description: String?,
    val providerProfiles: List<EnvProviderProfile> = emptyList(),
)

data class OAuthProviderEntry(
    val id: String,
    val name: String,
    val flow: String,
    val loggedIn: Boolean,
    val cliCommand: String?,
    val docsUrl: String?,
    val disconnectable: Boolean,
)

data class CustomEndpointEntry(
    val id: String,
    val name: String,
    val baseURL: String,
    val model: String?,
    val models: List<String>,
    val apiMode: String,
    val hasAPIKey: Boolean,
    val isCurrent: Boolean,
)

data class PoolRow(
    val id: String,
    val index: Int,
    val label: String,
    val source: String,
    val authType: String,
)

data class ProviderPool(val provider: String, val rows: List<PoolRow>)

data class EndpointCheck(
    val ok: Boolean,
    val reachable: Boolean,
    val message: String,
    val models: List<String>,
)

/** `/api/env` is a map of variable name to metadata; malformed rows are skipped. */
fun parseEnv(root: JsonObject): List<EnvEntry> = root.entries.mapNotNull { (variable, element) ->
    if (variable.isBlank()) return@mapNotNull null
    val row = element as? JsonObject ?: return@mapNotNull null
    EnvEntry(
        variable = variable,
        category = row["category"].str(),
        isSet = row["is_set"].bool(),
        isPassword = row["is_password"].bool(),
        provider = row["provider"].str(),
        providerLabel = row["provider_label"].str(),
        providerPrimary = row["provider_primary"].bool(),
        url = row["url"].str(),
        description = row["description"].str(),
        providerProfiles = (row["provider_profiles"] as? JsonArray).orEmpty().mapNotNull { item ->
            val profile = item as? JsonObject ?: return@mapNotNull null
            val provider = profile["provider"].str()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            EnvProviderProfile(
                provider = provider,
                providerLabel = profile["provider_label"].str(),
                url = profile["url"].str(),
                primary = profile["primary"].bool(),
            )
        },
    )
}.sortedBy { it.variable }

fun parseOAuthProviders(root: JsonObject): List<OAuthProviderEntry> =
    (root["providers"] as? JsonArray).orEmpty().mapNotNull { item ->
        val row = item as? JsonObject ?: return@mapNotNull null
        val id = row["id"].str()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val status = row["status"] as? JsonObject
        OAuthProviderEntry(
            id = id,
            name = row["name"].str().orEmpty(),
            flow = row["flow"].str().orEmpty(),
            loggedIn = status?.get("logged_in").bool(),
            cliCommand = row["cli_command"].str(),
            docsUrl = row["docs_url"].str(),
            disconnectable = row["disconnectable"].bool(),
        )
    }

fun parseCustomEndpoints(root: JsonObject): List<CustomEndpointEntry> =
    (root["endpoints"] as? JsonArray).orEmpty().mapNotNull { item ->
        val row = item as? JsonObject ?: return@mapNotNull null
        val id = row["id"].str()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        CustomEndpointEntry(
            id = id,
            name = row["name"].str().orEmpty(),
            baseURL = row["base_url"].str().orEmpty(),
            model = row["model"].str(),
            models = (row["models"] as? JsonArray).orEmpty().mapNotNull { it.str() },
            apiMode = row["api_mode"].str().orEmpty(),
            hasAPIKey = row["has_api_key"].bool(),
            isCurrent = row["is_current"].bool(),
        )
    }

fun parsePool(root: JsonObject): List<ProviderPool> =
    (root["providers"] as? JsonArray).orEmpty().mapNotNull { item ->
        val row = item as? JsonObject ?: return@mapNotNull null
        val provider = row["provider"].str()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val entries = (row["entries"] as? JsonArray).orEmpty().mapNotNull { entryItem ->
            val entry = entryItem as? JsonObject ?: return@mapNotNull null
            val id = entry["id"].str()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val index = entry["index"].int() ?: return@mapNotNull null
            PoolRow(
                id = id,
                index = index,
                label = entry["label"].str().orEmpty(),
                source = entry["source"].str().orEmpty(),
                authType = entry["auth_type"].str().orEmpty(),
            )
        }
        ProviderPool(provider = provider, rows = entries)
    }

private fun parseEndpointCheck(root: JsonObject): EndpointCheck = EndpointCheck(
    ok = root["ok"].bool(),
    reachable = root["reachable"].bool(),
    message = root["message"].str().orEmpty(),
    models = (root["models"] as? JsonArray).orEmpty().mapNotNull { it.str() },
)

private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonElement?.bool(): Boolean = (this as? JsonPrimitive)?.booleanOrNull ?: false

private fun JsonElement?.int(): Int? = (this as? JsonPrimitive)?.intOrNull

/** Providers, keys, OAuth and custom-endpoint REST routes (iOS `ProviderSettingsService`). */
class ProviderSettingsApi(private val http: DashboardHttp, private val config: ProfileConfigApi) {

    private fun profileQuery(profile: String, explicitDefault: Boolean = false): List<Pair<String, String>> =
        if (profile == DEFAULT_PROFILE && !explicitDefault) {
            emptyList()
        } else {
            listOf("profile" to profile)
        }

    /** Optional Hermes routes answer 404/405/410 on older hosts; those read as absent. */
    private suspend fun optional(block: suspend () -> JsonObject): JsonObject? = try {
        block()
    } catch (e: DashboardHttpException) {
        if (e.status == 404 || e.status == 405 || e.status == 410) null else throw e
    }

    suspend fun env(profile: String): List<EnvEntry> =
        parseEnv(http.json("GET", "/api/env", profileQuery(profile)))

    suspend fun oauthProviders(): List<OAuthProviderEntry> {
        val root = optional { http.json("GET", "/api/providers/oauth", profileQuery(DEFAULT_PROFILE, explicitDefault = true)) }
        return root?.let(::parseOAuthProviders).orEmpty()
    }

    suspend fun customEndpoints(profile: String): List<CustomEndpointEntry> {
        val root = optional { http.json("GET", "/api/providers/custom-endpoints", profileQuery(profile)) }
        return root?.let(::parseCustomEndpoints).orEmpty()
    }

    suspend fun pool(profile: String, shared: Boolean = false): List<ProviderPool> {
        val query = profileQuery(if (shared) DEFAULT_PROFILE else profile, explicitDefault = true)
        val root = optional { http.json("GET", "/api/credentials/pool", query) }
        return root?.let(::parsePool).orEmpty()
    }

    suspend fun checkKey(variable: String, value: String): ProviderCheck {
        val root = http.json(
            "POST",
            "/api/providers/validate",
            body = buildJsonObject {
                put("key", variable)
                put("value", value)
            },
        )
        return ProviderCheck(
            ok = root["ok"].bool(),
            reachable = root["reachable"].bool(),
            message = root["message"].str().orEmpty(),
        )
    }

    suspend fun addPoolKey(profile: String, provider: String, apiKey: String, label: String, shared: Boolean) {
        val query = if (shared) profileQuery(DEFAULT_PROFILE, explicitDefault = true) else profileQuery(profile)
        http.json(
            "POST",
            "/api/credentials/pool",
            query,
            buildJsonObject {
                put("provider", provider)
                put("api_key", apiKey)
                put("label", label)
            },
        )
    }

    /**
     * Deletes one row from the provider's key pool. Pass [shared] = true when
     * acting on the shared (main-profile) key pool, so the request always
     * targets the same pool as `addPoolKey(..., shared)`.
     */
    suspend fun deletePoolRow(
        profile: String,
        provider: String,
        index: Int,
        shared: Boolean = profile == DEFAULT_PROFILE,
    ) {
        val query = if (shared) profileQuery(DEFAULT_PROFILE, explicitDefault = true) else profileQuery(profile)
        http.json(
            "DELETE",
            "/api/credentials/pool/${pathId(provider)}/$index",
            query,
        )
    }

    /**
     * Re-reads the pool once and deletes the matching rows from highest index
     * down (1-based indices shift after each delete). Returns the ids whose
     * delete failed; rows already gone are not failures. Pass [shared] = true
     * when acting on the shared (main-profile) key pool, so both the re-read
     * and each delete target the same pool as `addPoolKey(..., shared)`.
     */
    suspend fun deletePoolRows(
        profile: String,
        provider: String,
        ids: Collection<String>,
        shared: Boolean = profile == DEFAULT_PROFILE,
    ): List<String> {
        if (ids.isEmpty()) return emptyList()
        val wanted = ids.toSet()
        val pools = pool(profile, shared = shared)
        val rows = pools.filter { it.provider == provider }
            .flatMap { it.rows }
            .filter { it.id in wanted }
            .sortedByDescending { it.index }
        val failed = mutableListOf<String>()
        for (row in rows) {
            try {
                deletePoolRow(profile, provider, row.index, shared = shared)
            } catch (e: IOException) {
                failed += row.id
            }
        }
        return failed
    }

    suspend fun saveEnvSetting(profile: String, key: String, value: String) {
        http.json(
            "PUT",
            "/api/env",
            profileQuery(profile),
            buildJsonObject {
                put("key", key)
                put("value", value)
                put("profile", profile)
                put("provider_setup", true)
            },
        )
    }

    suspend fun removeEnvVariables(profile: String, keys: Collection<String>): List<String> {
        val failed = mutableListOf<String>()
        for (key in keys) {
            try {
                http.json(
                    "DELETE",
                    "/api/env",
                    profileQuery(profile),
                    buildJsonObject {
                        put("key", key)
                        put("profile", profile)
                    },
                )
            } catch (e: DashboardHttpException) {
                if (e.status != 404 && e.status != 405 && e.status != 410) failed += key
            } catch (e: IOException) {
                failed += key
            }
        }
        return failed
    }

    suspend fun startSignIn(provider: String): ProviderSignIn? {
        val root = http.json(
            "POST",
            "/api/providers/oauth/${pathId(provider)}/start",
            profileQuery(DEFAULT_PROFILE, explicitDefault = true),
            JsonObject(emptyMap()),
        )
        val sessionId = root["session_id"].str()?.takeIf { it.isNotBlank() } ?: return null
        val userCode = root["user_code"].str()?.takeIf { it.isNotBlank() } ?: return null
        val intervalSeconds = (root["poll_interval"] as? JsonPrimitive)?.contentOrNull
            ?.toDoubleOrNull()
            ?.coerceAtLeast(1.0)
            ?: 5.0
        return ProviderSignIn(
            sessionId = sessionId,
            userCode = userCode,
            verificationUrl = root["verification_url"].str()?.takeIf { it.isNotBlank() },
            pollIntervalMs = (intervalSeconds * 1000).toLong(),
        )
    }

    suspend fun pollSignIn(provider: String, sessionId: String): SignInPoll {
        val root = http.json(
            "GET",
            "/api/providers/oauth/${pathId(provider)}/poll/${pathId(sessionId)}",
            listOf("profile" to DEFAULT_PROFILE, "wait" to "20"),
        )
        val outcome = when (root["status"].str()?.trim()?.lowercase()) {
            "pending" -> SignInOutcome.PENDING
            "approved" -> SignInOutcome.APPROVED
            "denied" -> SignInOutcome.DENIED
            "expired" -> SignInOutcome.EXPIRED
            "cancelled" -> SignInOutcome.CANCELLED
            else -> SignInOutcome.FAILED
        }
        return SignInPoll(outcome, root["error_message"].str())
    }

    suspend fun cancelSignIn(sessionId: String) {
        try {
            http.json(
                "DELETE",
                "/api/providers/oauth/sessions/${pathId(sessionId)}",
                profileQuery(DEFAULT_PROFILE, explicitDefault = true),
            )
        } catch (e: DashboardHttpException) {
            // Best-effort cleanup: a cancel that fails leaves nothing to retry.
        } catch (e: IOException) {
            // Same for a transport failure.
        }
    }

    suspend fun signOutOAuth(provider: String) {
        http.json(
            "DELETE",
            "/api/providers/oauth/${pathId(provider)}",
            profileQuery(DEFAULT_PROFILE, explicitDefault = true),
        )
    }

    suspend fun validateEndpoint(draft: CustomEndpointDraft): EndpointCheck {
        val root = http.json(
            "POST",
            "/api/providers/custom-endpoints/validate",
            body = draft.toJsonBody(forCheck = true),
        )
        return parseEndpointCheck(root)
    }

    suspend fun saveEndpoint(profile: String, draft: CustomEndpointDraft) {
        config.inWriteQueue {
            http.json(
                "POST",
                "/api/providers/custom-endpoints",
                profileQuery(profile),
                draft.toJsonBody(forCheck = false),
            )
        }
    }

    suspend fun removeEndpoint(profile: String, endpointId: String) {
        config.inWriteQueue {
            http.json(
                "DELETE",
                "/api/providers/custom-endpoints/${pathId(endpointId)}",
                profileQuery(profile),
            )
        }
    }

    suspend fun setKeyOrder(profile: String, provider: String, order: KeyOrder) {
        if (KeyOrder.settingKey(provider) == null) {
            throw IllegalArgumentException("Cannot set a key order for provider \"$provider\".")
        }
        config.update(profile) { cfg ->
            val strategies = ((cfg["credential_pool_strategies"] as? JsonObject) ?: JsonObject(emptyMap())).toMutableMap()
            strategies[provider] = JsonPrimitive(order.wire)
            val out = cfg.toMutableMap()
            out["credential_pool_strategies"] = JsonObject(strategies)
            JsonObject(out)
        }
    }

    /** Exact dot segments would navigate up a URL directory. */
    private fun pathId(id: String): String {
        if (id.isEmpty() || id == "." || id == ".." || '/' in id) {
            throw IOException("Could not build a safe Hermes request (invalid id). The operation was cancelled before any data changed.")
        }
        return id
    }

    private companion object {
        const val DEFAULT_PROFILE = "default"
    }
}
