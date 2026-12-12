package app.conduit.android.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * A bot's work settings as Edit Bot > Work shows them (iOS `BotWorkSettings`, `BotWorkstreams.swift`).
 * Kept by the plugin so every device shows the same values.
 */
data class BotWorkSettings(
    val policy: BotWorkPolicy = BotWorkPolicy.LOOKUPS,
    /** Policies this plugin accepts; older plugins omit it and accept `off`, `strict`, `lookups`. */
    val policies: List<BotWorkPolicy> = BotWorkPolicy.OLDER_POLICIES,
    val maxRunning: Int = 4,
    val maxRunningLimit: Int = 6,
    val afterRestart: AfterRestart = AfterRestart.CONTINUE,
    val approvals: Approvals = Approvals.CHATS,
    /** The bot's approval mode in Hermes ("manual", "smart", or "off"). */
    val chatApprovals: String = "manual",
    /** Model new workstreams start on; null for the Bot Chat's own model. */
    val workstreamModel: BotWorkModelSpec? = null,
    /** Null on plugins predating Coordination. */
    val coordination: Coordination? = null,
    /** Steps a Quick Things Here turn does in Bot Chat before handing off; null when unsupported. */
    val quickSteps: Int? = null,
    /** Step counts the plugin accepts. */
    val quickStepsChoices: List<Int> = emptyList(),
    /** Non-null when workstreams cannot run on this Hermes host. */
    val unavailable: String? = null,
) {
    enum class AfterRestart(val wire: String) {
        CONTINUE("continue"),
        ASK("ask"),
        ;

        companion object {
            fun fromWire(raw: String?): AfterRestart? = entries.firstOrNull { it.wire == raw }
        }
    }

    enum class Approvals(val wire: String) {
        /** As the bot's chats ask, by its approval mode in Hermes. */
        CHATS("chats"),
        /** User's own go-ahead before an irreversible step. */
        ASK("ask"),
        /** Approvals off in workstreams. */
        OFF("off"),
        ;

        companion object {
            fun fromWire(raw: String?): Approvals? = entries.firstOrNull { it.wire == raw }
        }
    }

    enum class Coordination(val wire: String) {
        OFF("off"),
        ASK("ask"),
        AUTO("auto"),
        ;

        companion object {
            fun fromWire(raw: String?): Coordination? = entries.firstOrNull { it.wire == raw }
        }
    }

    val isOn: Boolean get() = policy != BotWorkPolicy.OFF

    /**
     * Edit Bot > Work's Coordinate Work toggle (iOS `isOnSetting`): turning it on comes back
     * with [BotWorkPolicy.LOOKUPS], while a policy that is already on stays as it is.
     */
    fun withCoordinateWorkEnabled(enabled: Boolean): BotWorkSettings = copy(
        policy = if (enabled) {
            if (policy == BotWorkPolicy.OFF) BotWorkPolicy.LOOKUPS else policy
        } else {
            BotWorkPolicy.OFF
        },
    )

    /**
     * Choices shown in "What It Does Itself" (iOS `BotWorkSettingsView.policyChoices`):
     * Quick Things Here, optional Everything Here (gated on [policies] or current [policy]),
     * and Only Coordinates.
     */
    val availablePolicyChoices: List<BotWorkPolicy>
        get() = buildList {
            add(BotWorkPolicy.LOOKUPS)
            if (BotWorkPolicy.OPEN in policies || policy == BotWorkPolicy.OPEN) {
                add(BotWorkPolicy.OPEN)
            }
            add(BotWorkPolicy.STRICT)
        }

    /**
     * Positive step counts offered by the plugin, merged with the bot's current [quickSteps]
     * if absent, sorted ascending (iOS `BotWorkSettingsView.quickStepsChoices`).
     */
    val effectiveQuickStepsChoices: List<Int>
        get() {
            val counts = quickStepsChoices.filter { it > 0 }.toMutableList()
            val current = quickSteps
            if (current != null && current > 0 && current !in counts) {
                counts += current
            }
            return counts.distinct().sorted()
        }

    /**
     * Diff-only JSON payload containing only fields that changed from [from] (iOS `BotWorkSettings.change(from:)`).
     * Resetting [workstreamModel] to null emits `"workstream_model": null`.
     */
    fun change(from: BotWorkSettings): JsonObject = buildJsonObject {
        if (policy != from.policy) put("policy", policy.wire)
        if (maxRunning != from.maxRunning) put("max_running", maxRunning)
        if (afterRestart != from.afterRestart) put("after_restart", afterRestart.wire)
        if (approvals != from.approvals) put("workstream_approvals", approvals.wire)
        if (coordination != from.coordination && coordination != null) {
            put("coordination", coordination.wire)
        }
        if (quickSteps != from.quickSteps && quickSteps != null) {
            put("quick_steps", quickSteps)
        }
        if (workstreamModel != from.workstreamModel) {
            put("workstream_model", workstreamModel?.toJsonObject() ?: JsonNull)
        }
    }

    companion object {
        fun parse(response: JsonObject): BotWorkSettings? {
            if (response.workBool("ok") != true) return null
            val policy = BotWorkPolicy.fromWire(response.workStr("policy")) ?: return null
            val rawMaxRunning = response.workInt("max_running") ?: return null
            val limit = maxOf(response.workInt("max_running_limit") ?: rawMaxRunning, 1)
            val listed = (response["policies"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.let(BotWorkPolicy::fromWire) }
            val policies = if (listed.isNullOrEmpty()) BotWorkPolicy.OLDER_POLICIES else listed
            val quickSteps = response.workInt("quick_steps")?.takeIf { it > 0 }
            val quickStepsChoices = (response["quick_steps_choices"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> !p.isString }?.intOrNull }
                ?: emptyList()
            return BotWorkSettings(
                policy = policy,
                policies = policies,
                maxRunning = rawMaxRunning.coerceIn(1, limit),
                maxRunningLimit = limit,
                afterRestart = AfterRestart.fromWire(response.workStr("after_restart")) ?: AfterRestart.CONTINUE,
                approvals = Approvals.fromWire(response.workStr("workstream_approvals")) ?: Approvals.CHATS,
                chatApprovals = response.workStr("chat_approvals") ?: "manual",
                workstreamModel = BotWorkModelSpec.parse(response["workstream_model"]),
                coordination = Coordination.fromWire(response.workStr("coordination")),
                quickSteps = quickSteps,
                quickStepsChoices = quickStepsChoices,
                unavailable = response.workStr("unavailable")?.takeIf { it.isNotEmpty() },
            )
        }

        /** Caption for a chosen [policy] (iOS `BotWorkSettingsView.policyCaption`). */
        fun policyCaption(policy: BotWorkPolicy, botName: String): String = when (policy) {
            BotWorkPolicy.OPEN ->
                trf(
                    "%s does everything in its Bot Chat, and runs work in the background only when you ask or it’s clearly long. The chat is busy while it works.",
                    botName,
                )
            BotWorkPolicy.STRICT ->
                tr("Everything but cards, maps, notifications, memories and its questions to you runs in the background, so its Bot Chat is always free to talk.")
            BotWorkPolicy.LOOKUPS, BotWorkPolicy.OFF ->
                trf(
                    "%s answers and does quick things in its Bot Chat. Anything that takes longer runs in the background, and you’re told there when it’s done.",
                    botName,
                )
        }

        /** Caption for a chosen [coordination] mode (iOS `BotWorkSettingsView.coordinationCaption`). */
        fun coordinationCaption(coordination: Coordination, botName: String): String = when (coordination) {
            Coordination.ASK ->
                trf(
                    "%s follows what each workstream finds and changes. When one affects another, it tells you what it recommends and asks before it starts, stops or redirects work.",
                    botName,
                )
            Coordination.AUTO ->
                trf(
                    "%s keeps its workstreams in step on its own. When one affects another, it can start, stop or redirect work, and tells you in a line when it did.",
                    botName,
                )
            Coordination.OFF ->
                trf("%s only passes on what its workstreams report.", botName)
        }

        /** Caption for a chosen approvals mode (iOS `BotWorkSettingsView.approvalsCaption`). */
        fun approvalsCaption(settings: BotWorkSettings, botName: String): String = when {
            settings.approvals == Approvals.CHATS && settings.chatApprovals == "off" ->
                tr("Approvals are off for this bot in Hermes, so its chats and workstreams run without asking.")
            settings.approvals == Approvals.CHATS ->
                tr("Workstreams ask for approval as this bot’s chats do in Hermes.")
            settings.approvals == Approvals.ASK && settings.chatApprovals == "off" ->
                tr("Approvals are off for this bot in Hermes, so no approval card comes. Its workstreams are told to wait for your own go-ahead before a step that can’t be undone.")
            settings.approvals == Approvals.ASK ->
                trf("Before a step that can’t be undone, workstreams wait for your own go-ahead, never %s’s alone.", botName)
            else ->
                tr("Workstreams run commands without asking for approval. Commands Hermes never runs stay blocked.")
        }
    }
}
