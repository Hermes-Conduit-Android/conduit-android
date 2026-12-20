package app.conduit.android.data

import app.conduit.android.data.tr
import app.conduit.android.net.DashboardHttp
import app.conduit.android.net.DashboardHttpException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.Locale

/** One model of a provider's catalog row (iOS `ModelInfo`). */
data class ModelInfo(val id: String, val label: String?, val reasoningCapable: Boolean)

/** One provider row of `/api/model/options` (iOS `ProviderInfo`). */
data class ProviderInfo(
    val name: String,
    val models: List<ModelInfo>,
    val displayName: String? = null,
    val aliases: List<String> = emptyList(),
    /** Hermes marks the row backing the configured main model. */
    val isCurrent: Boolean = false,
    val quota: ProviderQuota? = null,
) {
    /** True when [provider] names this row by slug, display name or alias. */
    fun matches(provider: String): Boolean {
        val wanted = normalized(provider)
        if (wanted.isEmpty()) return false
        return (listOf(name, displayName.orEmpty()) + aliases).any { normalized(it) == wanted }
    }

    /** Picker label: the catalog's display name, else the slug. */
    val title: String get() = displayName?.trim().orEmpty().ifEmpty { name }

    companion object {
        fun normalized(value: String): String = value.trim().lowercase(Locale.ROOT)
    }
}

/** The provider row named by slug, display name or alias; an exact slug match wins over an alias match. */
fun List<ProviderInfo>.rowNamed(provider: String): ProviderInfo? {
    val wanted = ProviderInfo.normalized(provider)
    if (wanted.isEmpty()) return null
    return firstOrNull { ProviderInfo.normalized(it.name) == wanted } ?: firstOrNull { it.matches(provider) }
}

/** The reasoning levels of iOS `ReasoningEffortLevel`. */
enum class ReasoningLevel(val word: String, private val titleEn: String) {
    OFF("none", "Off"),
    MINIMAL("minimal", "Minimal"),
    LOW("low", "Low"),
    MEDIUM("medium", "Medium"),
    HIGH("high", "High"),
    XHIGH("xhigh", "Extra High"),
    MAX("max", "Max"),
    ULTRA("ultra", "Ultra");
    val title: String get() = tr(titleEn)

    companion object {
        /** The level for the runtime's effort word, where empty means off; null for a word we don't offer. */
        fun fromWord(runtimeEffort: String): ReasoningLevel? {
            val word = runtimeEffort.trim().lowercase(Locale.ROOT)
            val key = if (word.isEmpty() || word == "off") "none" else word
            return entries.firstOrNull { it.word == key }
        }

        /** What to show for a runtime effort word: the level's title, or the raw word made readable. */
        fun displayTitle(runtimeEffort: String): String =
            fromWord(runtimeEffort)?.title
                ?: runtimeEffort.trim().replace('-', ' ').replace('_', ' ')
                    .split(' ').filter { it.isNotEmpty() }
                    .joinToString(" ") { it.lowercase(Locale.ROOT).replaceFirstChar { c -> c.uppercase() } }
    }
}

/** Settings > Models & providers > Default model (iOS `ProfileModelDefaults`). */
data class ProfileModelDefaults(
    val providers: List<ProviderInfo>,
    val model: String,
    val provider: String,
    val reasoning: String,
) {
    /**
     * The picker selection for the saved default. The saved provider can be
     * spelled differently from the row slug (display name, `custom:<key>`,
     * or `auto`), so match like Hermes Desktop and fall back to the row
     * Hermes marks current or the only row listing the saved model. A saved
     * default no row vouches for is shown as saved, never swapped for the
     * first row; the first row is used only when nothing is saved.
     */
    val selection: Pair<String, String>
        get() {
            val row = providers.firstOrNull { it.matches(provider) }
                ?: providers.firstOrNull { it.isCurrent }
                ?: uniqueRow(model)
            if (row != null) return row.name to model.ifEmpty { row.models.firstOrNull()?.id.orEmpty() }
            val first = providers.firstOrNull()
            if (first == null || ProviderInfo.normalized(provider).isNotEmpty() || ProviderInfo.normalized(model).isNotEmpty()) {
                return provider to model
            }
            return first.name to first.models.firstOrNull()?.id.orEmpty()
        }

    private fun uniqueRow(listing: String): ProviderInfo? {
        val wanted = ProviderInfo.normalized(listing)
        if (wanted.isEmpty()) return null
        return providers.filter { row -> row.models.any { ProviderInfo.normalized(it.id) == wanted } }.singleOrNull()
    }
}

/** What `POST /api/model/set` said when the pick needs confirming first. */
class ModelConfirmRequired(message: String) : IOException(message)

/** Answer to a session-scoped model switch (iOS `ModelSwitchOutcome`, HermesClient.swift:6423). */
data class ModelSwitchOutcome(
    val model: String,
    val confirmRequired: Boolean = false,
    val confirmMessage: String = "",
    val deferred: Boolean = false,
)

/**
 * The Model page's reads and its save, ported from iOS
 * `AppState+ProfileConfig.swift` (`loadProfileModelDefaults`,
 * `profileModelDefaults`, `setProfileMainModel`).
 */
class ModelApi(private val http: DashboardHttp, private val config: ProfileConfigApi) {

    suspend fun load(profile: String, refresh: Boolean = false): ProfileModelDefaults {
        val query = profileQuery(profile)
        val optionsQuery = listOf("explicit_only" to "true") + query
        val refreshed = if (!refresh) null else try {
            http.json("GET", "/api/model/options", optionsQuery + ("refresh" to "true"))
        } catch (e: DashboardHttpException) {
            if (e.status != 400 && e.status != 422) throw e
            null
        }
        val options = refreshed ?: http.json("GET", "/api/model/options", optionsQuery)
        val info = http.json("GET", "/api/model/info", query)
        val cfg = http.json("GET", "/api/config", query)
        return parse(options, info, cfg)
    }

    /**
     * Saves the main model: `POST /api/model/set`, then the profile config's
     * `model.default`, `model.provider` and reasoning effort.
     * @throws ModelConfirmRequired when Hermes asks to confirm the model first.
     */
    suspend fun setMain(profile: String, provider: String, model: String, reasoning: String) {
        // In turn with every other config save: Hermes writes the profile config for it.
        val reply = config.inWriteQueue {
            http.json("POST", "/api/model/set", profileQuery(profile), buildJsonObject {
                put("model", model)
                put("provider", provider)
                put("scope", "main")
                put("profile", profile)
            })
        }
        if ((reply["confirm_required"] as? JsonPrimitive)?.booleanOrNull == true) {
            throw ModelConfirmRequired(
                (reply["confirm_message"] as? JsonPrimitive)?.contentOrNull
                    ?: tr("Hermes requires confirmation before using this model."),
            )
        }
        config.update(profile) { cfg -> withMainModel(cfg, provider, model, reasoning) }
    }

    private fun profileQuery(profile: String): List<Pair<String, String>> =
        if (profile == "default") emptyList() else listOf("profile" to profile)

    companion object {
        fun providers(options: JsonObject): List<ProviderInfo> =
            (options["providers"] as? JsonArray).orEmpty().mapNotNull(::provider)

        private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

        private fun provider(element: JsonElement): ProviderInfo? {
            val obj = element as? JsonObject ?: return null
            val name = obj["slug"].str() ?: obj["id"].str() ?: obj["name"].str()
            if (name.isNullOrEmpty()) return null
            val models = (obj["models"] as? JsonArray).orEmpty().mapNotNull { model ->
                val id = model.str()
                if (!id.isNullOrEmpty()) return@mapNotNull ModelInfo(id, null, false)
                val item = model as? JsonObject ?: return@mapNotNull null
                val itemId = item["id"].str() ?: item["model"].str() ?: item["name"].str()
                if (itemId.isNullOrEmpty()) null
                else ModelInfo(itemId, item["label"].str(), (item["reasoning"] as? JsonPrimitive)?.booleanOrNull ?: false)
            }
            return ProviderInfo(
                name = name,
                models = models,
                displayName = obj["name"].str(),
                aliases = (obj["aliases"] as? JsonArray).orEmpty().mapNotNull { it.str() },
                isCurrent = (obj["is_current"] as? JsonPrimitive)?.booleanOrNull ?: false,
                quota = ProviderQuota.fromRow(obj),
            )
        }

        /**
         * The profile config is the persisted default: Hermes stores it under
         * `model.default` and `model.provider`, but `/api/config` flattens
         * `model` to the bare string and drops the provider, so the provider
         * comes from `/api/model/info` or the options' current selection.
         */
        fun parse(options: JsonObject, info: JsonObject, config: JsonObject): ProfileModelDefaults {
            val modelConfig = config["model"] as? JsonObject
            val model = listOf(modelConfig?.get("default").str(), config["model"].str(), info["model"].str(), options["model"].str())
                .mapNotNull { it?.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
            val provider = listOf(modelConfig?.get("provider").str(), info["provider"].str(), options["provider"].str())
                .mapNotNull { it?.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
            return ProfileModelDefaults(providers(options), model, provider, reasoningEffort(config))
        }

        /** `agent.reasoning_effort`, else the older `reasoning` / `reasoning_effort`; medium when unset. */
        fun reasoningEffort(config: JsonObject): String {
            val agent = (config["agent"] as? JsonObject)?.get("reasoning_effort")
            for (value in listOf(agent, config["reasoning"], config["reasoning_effort"])) {
                val primitive = value as? JsonPrimitive ?: continue
                if (primitive is JsonNull) continue
                if (!primitive.isString) {
                    // A bare true/false: false turns reasoning off, true says nothing about the level.
                    val flag = primitive.booleanOrNull
                    if (flag == false) return "none"
                    if (flag == true) continue
                }
                val text = primitive.contentOrNull?.trim()?.lowercase(Locale.ROOT).orEmpty()
                if (text.isEmpty()) continue
                return if (text == "false" || text == "off" || text == "disabled") "none" else text
            }
            return "medium"
        }

        /** The config with the main model and reasoning effort set (iOS `setProfileMainModel`'s write). */
        fun withMainModel(config: JsonObject, provider: String, model: String, reasoning: String): JsonObject {
            val modelConfig = (config["model"] as? JsonObject).orEmpty().toMutableMap()
            modelConfig["default"] = JsonPrimitive(model)
            modelConfig["provider"] = JsonPrimitive(provider)
            val agent = (config["agent"] as? JsonObject).orEmpty().toMutableMap()
            agent["reasoning_effort"] = JsonPrimitive(reasoning)
            val out = config.toMutableMap()
            out["model"] = JsonObject(modelConfig)
            out["agent"] = JsonObject(agent)
            out.remove("reasoning")
            return JsonObject(out)
        }

        private fun JsonObject?.orEmpty(): JsonObject = this ?: JsonObject(emptyMap())
    }
}
