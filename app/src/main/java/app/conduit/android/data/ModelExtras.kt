package app.conduit.android.data

import app.conduit.android.net.DashboardHttp
import app.conduit.android.net.dashboardErrorMessage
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

/**
 * One `fallback_providers` entry: the model Hermes tries when the default
 * fails (iOS `ProfileFallbackModel`). Hand-written routing (`base_url`,
 * `key_env`, `api_mode`…) is kept in [extras] so a save never drops it.
 */
data class ProfileFallbackModel(
    val provider: String,
    val model: String,
    val extras: Map<String, JsonElement> = emptyMap(),
) {
    val isComplete: Boolean get() = provider.isNotBlank() && model.isNotBlank()

    fun toJson(): JsonObject = JsonObject(extras + mapOf("provider" to JsonPrimitive(provider), "model" to JsonPrimitive(model)))

    companion object {
        /** Reads the raw config value: a list of `{provider, model, …}` objects, or legacy "provider/model" strings. */
        fun list(value: JsonElement?): List<ProfileFallbackModel> =
            (value as? JsonArray).orEmpty().mapNotNull { item ->
                if (item is JsonObject) {
                    return@mapNotNull ProfileFallbackModel(
                        provider = item.text("provider").orEmpty(),
                        model = item.text("model").orEmpty(),
                        extras = item.filterKeys { it != "provider" && it != "model" },
                    )
                }
                val text = (item as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
                if (text.isNullOrEmpty()) return@mapNotNull null
                val slash = text.indexOf('/')
                if (slash <= 0) ProfileFallbackModel("", text)
                else ProfileFallbackModel(text.substring(0, slash), text.substring(slash + 1))
            }

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    }
}

/**
 * A fallback list that may follow another one: the subagents'
 * (`delegation.fallback_providers`) follow the chat's while unset (null); an
 * empty list of their own turns fallback off (iOS `ProfileFallbackChain`).
 */
data class ProfileFallbackChain(val inherits: Boolean = false, val entries: List<ProfileFallbackModel> = emptyList()) {
    companion object {
        fun delegationIn(config: JsonObject): ProfileFallbackChain {
            val value = (config["delegation"] as? JsonObject)?.get("fallback_providers")
            return ProfileFallbackChain(inherits = value == null || value is JsonNull, entries = ProfileFallbackModel.list(value))
        }
    }
}

/** A row of `/api/model/auxiliary`'s tasks (iOS `VoiceReplyModelSetting`). */
data class HelperModelSetting(
    val task: String,
    /** `auto` with an empty model follows the chat's model. */
    val provider: String,
    val model: String,
    /** Null follows the chat's reasoning; `none` is off. */
    val reasoningEffort: String?,
    /** An endpoint of the slot's own; Hermes keeps it while the provider stays, so a save never sends it. */
    val baseUrl: String? = null,
) {
    /** A provider pinned without a model: Hermes runs that provider's default model, not the chat's. */
    val providerOnly: Boolean get() = model.isEmpty() && provider.isNotEmpty() && provider != "auto"

    /** Follows the chat's model. */
    val followsChats: Boolean get() = model.isEmpty() && !providerOnly

    /** The slot's own endpoint by host (and port), never its path or any credentials in it. */
    val endpointHost: String?
        get() {
            val url = baseUrl ?: return null
            val rest = url.substringAfter("://", "").substringBefore('/').substringBefore('?').substringAfterLast('@')
            return rest.ifEmpty { null }
        }

    /** The slot on another model. Hermes drops the slot's own endpoint when the provider changes. */
    fun withModel(provider: String, model: String): HelperModelSetting =
        copy(provider = provider, model = model, baseUrl = baseUrl.takeIf { provider == this.provider })

    /** `POST /api/model/set` body. An explicit null reasoning means "same as chats". */
    fun assignmentBody(profile: String, confirmed: Boolean = false): JsonObject = buildJsonObject {
        put("scope", "auxiliary")
        put("task", task)
        put("provider", provider.ifEmpty { "auto" })
        put("model", model)
        put("reasoning_effort", reasoningEffort)
        put("profile", profile)
        if (confirmed) put("confirm_expensive_model", true)
    }

    companion object {
        fun row(row: JsonObject): HelperModelSetting? {
            fun text(key: String) = (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim().orEmpty()
            val task = text("task")
            if (task.isEmpty()) return null
            return HelperModelSetting(
                task = task,
                provider = text("provider").ifEmpty { "auto" },
                model = text("model"),
                reasoningEffort = text("reasoning_effort").ifEmpty { null },
                baseUrl = text("base_url").ifEmpty { null },
            )
        }
    }
}

/** One helper model slot as Models & providers lists it (iOS `HelperModelSlot`). */
data class HelperModelSlot(
    val setting: HelperModelSetting,
    val title: String,
    /** What the slot does, under its pickers. */
    val caption: String,
    /** A plugin slot that follows another slot while unpinned: that slot's title. */
    val followsTitle: String?,
) {
    val id: String get() = setting.task

    /** The model it runs on, or what it follows. */
    val value: String
        get() {
            if (setting.followsChats) {
                return followsTitle?.let { trf("Same as %s", it) } ?: tr("Same as chats")
            }
            val model = if (setting.providerOnly) trf("%s default", setting.provider) else setting.model
            return setting.endpointHost?.let { "$model · $it" } ?: model
        }

    private class Words(val title: String, val caption: String)

    companion object {
        /** Pulse's memory runs on the main profile only, and Settings > Pulse sets it there. */
        val setElsewhere = setOf("pulse_memory")
        const val GROUP_ROUTER = "group_router"
        const val VOICE_CHAT = "voice_chat"
        /** Slots Hermes reads only from the default profile. */
        val defaultProfileOnly = setOf(GROUP_ROUTER)

        /** Hermes labels its own slots in its web page, not in the answer, so Conduit names them (iOS wording). */
        private val builtIn: Map<String, Words> = mapOf(
            "vision" to Words("Image reading", "Reads pictures and screenshots for a chat model that can't see them."),
            "compression" to Words("Compaction", "Summarizes a long chat so it still fits the model's context."),
            "skills_hub" to Words("Skill search", "Finds skills in the Skills Hub."),
            "approval" to Words("Smart approvals", "Decides which commands are safe to run without asking you, when smart approvals are on."),
            "mcp" to Words("MCP sampling", "Answers when an MCP server asks Hermes’ model to write something. It doesn’t choose tools."),
            "title_generation" to Words("Chat titles", "Names new chats."),
            "review" to Words("Code review", "Runs the /review command's reviewer."),
            VOICE_CHAT to Words(
                "Voice replies",
                "The model Hermes answers you with in a voice conversation. Reasoning is off by default so replies start sooner; typed messages keep the chat's model. Hermes Desktop uses this setting too.",
            ),
            "triage_specifier" to Words("Kanban task details", "Fills in a new Kanban task's details."),
            "kanban_decomposer" to Words("Kanban task splitting", "Splits a Kanban task into smaller ones."),
            "profile_describer" to Words("Profile descriptions", "Writes a profile's description."),
            "curator" to Words("Skill curator", "Reviews how skills are used and suggests improvements."),
            BackgroundReview.TASK to Words(
                "Background review",
                "Every few turns, looks back over a chat to decide what goes into memory and which skills to improve. Its reasoning applies only on a model of its own, which starts without the chat’s prompt cache.",
            ),
            GROUP_ROUTER to Words(
                "Group router",
                "Picks who answers a message that names nobody, in group chats set to pick automatically. Hermes uses this profile’s choice for every group chat on this Hermes.",
            ),
            "conduit_predict" to Words("Conduit predictions", "Suggested replies and draft guesses in Conduit, when Predictive uses the fast model."),
            "conduit_work_watch" to Words(
                "Conduit work watch",
                "Reads what a bot’s workstreams report while they work and tells its Bot Chat when one may affect another.",
            ),
        )

        private fun title(task: String, label: String?): String {
            builtIn[task]?.let { return tr(it.title) }
            label?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            // A slot a newer Hermes added: its key, readable.
            return task.replace('_', ' ').replaceFirstChar { it.uppercase() }
        }

        private fun caption(task: String, hint: String?): String =
            builtIn[task]?.let { tr(it.caption) } ?: hint?.trim().orEmpty()

        /** The slots of a `/api/model/auxiliary` answer, in Hermes' order: built-ins, then the plugins'. */
        fun slots(response: JsonObject, includingSetElsewhere: Boolean = false, inDefaultProfile: Boolean = true): List<HelperModelSlot> {
            val rows = (response["tasks"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            fun str(row: JsonObject, key: String) = (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            val titles = LinkedHashMap<String, String>()
            for (row in rows) {
                val task = str(row, "task") ?: continue
                titles.putIfAbsent(task, title(task, str(row, "label")))
            }
            return rows.mapNotNull { row ->
                val setting = HelperModelSetting.row(row) ?: return@mapNotNull null
                if (!includingSetElsewhere && setting.task in setElsewhere) return@mapNotNull null
                if (!includingSetElsewhere && !inDefaultProfile && setting.task in defaultProfileOnly) return@mapNotNull null
                val inherits = str(row, "inherit_from")?.takeIf { it.isNotEmpty() }
                HelperModelSlot(
                    setting = setting,
                    title = titles[setting.task] ?: setting.task,
                    caption = caption(setting.task, str(row, "hint")),
                    followsTitle = inherits?.let { titles[it] ?: it },
                )
            }
        }
    }
}

/** When Hermes reviews a chat by itself: keys of the profile's config (iOS `HelperModelSlot.OnOff` and `Interval`). */
object BackgroundReview {
    const val TASK = "background_review"
    const val ENABLED = "auxiliary.background_review.enabled"
    const val MEMORY_INTERVAL = "memory.nudge_interval"
    const val SKILL_INTERVAL = "skills.creation_nudge_interval"
    val keys = listOf(ENABLED, MEMORY_INTERVAL, SKILL_INTERVAL)

    /** Hermes' default for both intervals. */
    private const val DEFAULT_INTERVAL = 10

    fun isOn(values: Map<String, ProfileSettingValue>): Boolean = values[ENABLED]?.boolValue ?: true

    fun interval(values: Map<String, ProfileSettingValue>, key: String): Int =
        values[key]?.textValue?.trim()?.toIntOrNull() ?: DEFAULT_INTERVAL

    /** A typed interval: digits only, 0 turning that review off. Null when it isn't one. */
    fun parseInterval(raw: String): Int? =
        raw.trim().takeIf { text -> text.length in 1..9 && text.all { it in '0'..'9' } }?.toInt()
}

/** What saving a helper slot answered. */
sealed class HelperModelSaveResult {
    object Saved : HelperModelSaveResult()
    data class NeedsConfirmation(val message: String) : HelperModelSaveResult()
    data class Refused(val message: String) : HelperModelSaveResult()
}

/**
 * Settings > Models & providers' Fallback models and Helper models, ported
 * from iOS `AppState+ProfileConfig.swift` (fallbacks) and
 * `AppState+HelperModels.swift` (helpers).
 */
class ModelExtrasApi(private val http: DashboardHttp, private val config: ProfileConfigApi) {

    private fun profileQuery(profile: String): List<Pair<String, String>> =
        if (profile == "default") emptyList() else listOf("profile" to profile)

    /** The profile's `fallback_providers`. */
    suspend fun fallbacks(profile: String): List<ProfileFallbackModel> =
        ProfileFallbackModel.list(config.readConfig(profile)["fallback_providers"])

    /** Saves the complete entries in order: `PUT /api/config` replaces lists, so the whole list goes up. */
    suspend fun setFallbacks(profile: String, entries: List<ProfileFallbackModel>) {
        val list = JsonArray(entries.filter { it.isComplete }.map { it.toJson() })
        config.update(profile) { cfg -> JsonObject(cfg + ("fallback_providers" to list)) }
    }

    /** The subagents' own fallbacks (`delegation.fallback_providers`). */
    suspend fun delegateFallbacks(profile: String): ProfileFallbackChain =
        ProfileFallbackChain.delegationIn(config.readConfig(profile))

    /** Null follows the chat's fallbacks; an empty list turns fallback off for subagents. */
    suspend fun setDelegateFallbacks(profile: String, chain: ProfileFallbackChain) {
        val value: JsonElement = if (chain.inherits) JsonNull else JsonArray(chain.entries.filter { it.isComplete }.map { it.toJson() })
        config.update(profile) { cfg ->
            val delegation = (cfg["delegation"] as? JsonObject).orEmpty()
            JsonObject(cfg + ("delegation" to JsonObject(delegation + ("fallback_providers" to value))))
        }
    }

    /** Hermes' helper model slots (`/api/model/auxiliary`) for the profile. */
    suspend fun helperModels(profile: String): List<HelperModelSlot> =
        HelperModelSlot.slots(
            http.json("GET", "/api/model/auxiliary", profileQuery(profile)),
            inDefaultProfile = profile == "default",
        )

    /** Writes a helper slot (`POST /api/model/set`, scope auxiliary), in turn with every other config save. */
    suspend fun setHelperModel(profile: String, setting: HelperModelSetting, confirmed: Boolean = false): HelperModelSaveResult =
        try {
            val result = config.inWriteQueue {
                http.json("POST", "/api/model/set", profileQuery(profile), setting.assignmentBody(profile, confirmed))
            }
            if ((result["confirm_required"] as? JsonPrimitive)?.booleanOrNull == true) {
                HelperModelSaveResult.NeedsConfirmation(
                    (result["confirm_message"] as? JsonPrimitive)?.contentOrNull
                        ?: tr("Hermes requires confirmation before using this model."),
                )
            } else {
                HelperModelSaveResult.Saved
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: IOException) {
            HelperModelSaveResult.Refused(trf("Could not save the helper model: %s", dashboardErrorMessage(e)))
        }

    private fun JsonObject?.orEmpty(): JsonObject = this ?: JsonObject(emptyMap())
}
