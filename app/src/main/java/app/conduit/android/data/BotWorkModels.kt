package app.conduit.android.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlin.math.abs
import kotlin.math.floor

/**
 * What a bot's Bot Chat does itself (iOS `BotWorkSettings.Policy`, `BotWorkstreams.swift`).
 *
 * - [OFF]: workstreams are off; Bot Chat does everything itself.
 * - [STRICT]: Only Coordinates.
 * - [LOOKUPS]: Quick Things Here.
 * - [OPEN]: Everything Here.
 */
enum class BotWorkPolicy(val wire: String) {
    OFF("off"),
    STRICT("strict"),
    LOOKUPS("lookups"),
    OPEN("open"),
    ;

    companion object {
        /** Policies accepted by plugins predating Everything Here (`open`). */
        val OLDER_POLICIES: List<BotWorkPolicy> = listOf(OFF, STRICT, LOOKUPS)

        fun fromWire(raw: String?): BotWorkPolicy? = entries.firstOrNull { it.wire == raw }
    }
}

/** Kind of a row in `/api/plugins/conduit_push/workstreams` (iOS `BotWorkItem.Kind`). */
enum class BotWorkKind(val wire: String) {
    WORKSTREAM("workstream"),
    ASK_OUT("ask_out"),
    ASK_IN("ask_in"),
    ;

    companion object {
        fun fromWire(raw: String?): BotWorkKind? = entries.firstOrNull { it.wire == raw }
    }
}

/** Direct actions the user can perform on a workstream (iOS `BotWorkItem.Action` non-manage subset). */
enum class BotWorkAction(val wire: String) {
    SEND("send"),
    STOP("stop"),
    CONTINUE("continue"),
    CHECK("check"),
    APPROVE("approve"),
    DENY("deny"),
    ;

    companion object {
        fun fromWire(raw: String?): BotWorkAction? = entries.firstOrNull { it.wire == raw }
    }
}

/** Filing/coordination actions offered on a work row (`manage`, iOS `BotWorkItem.Action` manage subset). */
enum class BotWorkManageAction(val wire: String) {
    PIN("pin"),
    UNPIN("unpin"),
    RESOLVE("resolve"),
    REOPEN("reopen"),
    LEAVE_ALONE("leave_alone"),
    COORDINATE("coordinate"),
    ;

    companion object {
        fun fromWire(raw: String?): BotWorkManageAction? = entries.firstOrNull { it.wire == raw }
    }
}

/** A line of a workstream's own checklist (`work_progress`, iOS `BotWorkItem.Step`). */
data class BotWorkChecklistItem(
    val index: Int,
    val step: String,
    val state: State,
) {
    enum class State(val wire: String) {
        DONE("done"),
        DOING("doing"),
        TODO("todo"),
        ;

        companion object {
            fun fromWire(raw: String?): State? = entries.firstOrNull { it.wire == raw }
        }
    }

    /** Alias matching iOS `BotWorkItem.Step.text`. */
    val text: String get() = step
}

/**
 * Pure-Kotlin representation of a workstream's checklist rendered as a chat plan
 * (iOS `AgentPlan` / `AgentPlanItem` produced by `BotWorkItem.checklistPlan`).
 */
data class BotWorkPlanItem(
    val id: String,
    val content: String,
    val status: Status,
) {
    enum class Status { COMPLETED, IN_PROGRESS, PENDING }
}

/** Checklist plan for a workstream chat's Tasks bar. */
data class BotWorkPlan(val items: List<BotWorkPlanItem>)

/**
 * The approval a workstream waits on (iOS `BotWorkItem.Approval`).
 *
 * When [approvable] is false or [command] is blank, the card shows deny-only
 * ([isApprovable] == false).
 */
data class BotWorkApproval(
    val requestId: String,
    val command: String,
    val description: String = "",
    val approvable: Boolean = true,
) {
    val isApprovable: Boolean
        get() = approvable && command.trim().isNotEmpty()

    companion object {
        fun parse(element: JsonElement?): BotWorkApproval? {
            val obj = element as? JsonObject ?: return null
            val requestId = obj.workStr("request_id") ?: return null
            if (requestId.isEmpty()) return null
            val command = obj.workStr("command").orEmpty()
            val description = obj.workStr("description").orEmpty()
            val approvable = obj.workBool("approvable") ?: true
            return BotWorkApproval(
                requestId = requestId,
                command = command,
                description = description,
                approvable = approvable,
            )
        }
    }
}

/**
 * A model spec Hermes' `session.create` accepts, as kept by the plugin (iOS `BotWorkSettings.Model`).
 *
 * An empty [model] with a non-empty [reasoningEffort] means "Same as Bot Chat" with its own
 * reasoning level ([followsBotChat] == true); [provider] is dropped whenever [model] is empty.
 */
data class BotWorkModelSpec(
    val model: String = "",
    val provider: String = "",
    val reasoningEffort: String = "",
) {
    /** No model of its own: inherits the Bot Chat's model (possibly with a custom [reasoningEffort]). */
    val followsBotChat: Boolean get() = model.isEmpty()

    fun toJsonObject(): JsonObject = buildJsonObject {
        if (model.isNotEmpty()) put("model", model)
        if (model.isNotEmpty() && provider.isNotEmpty()) put("provider", provider)
        if (reasoningEffort.isNotEmpty()) put("reasoning_effort", reasoningEffort)
    }

    companion object {
        fun parse(element: JsonElement?): BotWorkModelSpec? {
            val obj = element as? JsonObject ?: return null
            val model = obj.workStr("model")?.trim().orEmpty()
            val effort = obj.workStr("reasoning_effort")?.trim().orEmpty()
            if (model.isEmpty() && effort.isEmpty()) return null
            val provider = if (model.isEmpty()) "" else obj.workStr("provider").orEmpty()
            return BotWorkModelSpec(
                model = model,
                provider = provider,
                reasoningEffort = effort,
            )
        }
    }
}

/**
 * Who drives a bot's screen as the plugin keeps it (`screen_lock`, iOS `BotScreenUse` in `BotScreen.swift`).
 */
data class BotScreenUse(
    val controlling: Entry? = null,
    val last: Entry? = null,
    val waiting: List<String> = emptyList(),
) {
    data class Entry(
        val sessionId: String,
        /** "workstream", "bot_chat", or "chat". */
        val kind: String = "chat",
        val ref: String = "",
        val title: String = "",
        val label: String = "",
        val at: Double? = null,
    ) {
        fun isChat(inIds: Set<String>): Boolean = sessionId in inIds
    }

    /** Alias matching iOS `BotScreenUse.waitingRefs`. */
    val waitingRefs: List<String> get() = waiting

    companion object {
        fun parse(element: JsonElement?): BotScreenUse? {
            val obj = element as? JsonObject ?: return null
            val waiting = (obj["waiting"] as? JsonArray).orEmpty().mapNotNull { row ->
                (row as? JsonObject)?.workStr("ref")?.takeIf { it.isNotEmpty() }
            }
            return BotScreenUse(
                controlling = parseEntry(obj["controlling"]),
                last = parseEntry(obj["last"]),
                waiting = waiting,
            )
        }

        private fun parseEntry(element: JsonElement?): Entry? {
            val row = element as? JsonObject ?: return null
            val id = row.workStr("session_id") ?: return null
            if (id.isEmpty()) return null
            val at = row.workDouble("at") ?: row.workDouble("since")
            return Entry(
                sessionId = id,
                kind = row.workStr("kind") ?: "chat",
                ref = row.workStr("ref").orEmpty(),
                title = row.workStr("title").orEmpty(),
                label = row.workStr("label").orEmpty(),
                at = at,
            )
        }

        /** How a chat holding the screen is named (iOS `BotScreenUse.name(of:openChat:)`). */
        fun name(of: Entry, openChat: Set<String> = emptySet()): String {
            if (of.isChat(openChat)) return tr("this chat")
            return when {
                of.kind == "workstream" && of.ref.isNotEmpty() -> of.ref
                of.kind == "bot_chat" -> tr("the Bot Chat")
                else -> of.title.ifEmpty { tr("another chat") }
            }
        }

        /** The line saying which chat drives the screen now (iOS `BotScreenUse.controllingLine`). */
        fun controllingLine(entry: Entry, openChat: Set<String> = emptySet()): String =
            if (entry.isChat(openChat)) {
                tr("This chat is using the screen")
            } else {
                trf("%s is using the screen", name(entry, openChat))
            }

        /** Which bot's screen a chat's menu opens, or null for none (iOS `BotScreenUse.menuProfile`). */
        fun menuProfile(
            inRoom: Boolean,
            botChatProfile: String?,
            workstreamProfile: String?,
            savedCopy: Boolean,
            sessionId: String?,
            rowProfile: String?,
            activeProfile: String,
        ): String? {
            if (inRoom) return null
            val direct = botChatProfile ?: workstreamProfile
            if (direct != null) return direct
            if (savedCopy || sessionId.isNullOrEmpty()) return null
            if (!rowProfile.isNullOrEmpty()) return rowProfile
            return activeProfile
        }
    }
}

/**
 * How the user answers a coordination question (`work_propose`, iOS `BotQuestionAnswer`).
 */
sealed interface BotQuestionAnswer {
    val action: String
    val body: JsonObject

    data object Approve : BotQuestionAnswer {
        override val action: String = "approve"
        override val body: JsonObject = EMPTY_JSON_OBJECT
    }

    data object Decline : BotQuestionAnswer {
        override val action: String = "decline"
        override val body: JsonObject = EMPTY_JSON_OBJECT
    }

    data object Dismiss : BotQuestionAnswer {
        override val action: String = "dismiss"
        override val body: JsonObject = EMPTY_JSON_OBJECT
    }

    data class Choice(val choice: String) : BotQuestionAnswer {
        override val action: String = "answer"
        override val body: JsonObject = buildJsonObject { put("choice", choice) }
    }
}

/**
 * What a Bot Chat did to keep its workstreams in step over the last day (iOS `BotWorkCoordination`).
 */
data class BotWorkCoordination(
    /** "off", "ask", or "auto". */
    val mode: String,
    val items: List<CoordinationItem>,
) {
    enum class Kind(val wire: String) {
        FLAG("flag"),
        SENT("sent"),
        PROPOSAL("proposal"),
        ;

        companion object {
            fun fromWire(raw: String?): Kind? = entries.firstOrNull { it.wire == raw }
        }
    }

    /** A line of evidence behind a coordination item (iOS `BotWorkCoordination.Line`). */
    data class WhyEntry(
        val id: Int,
        val ref: String,
        val title: String,
        /** "found", "assumes", "changed", "user", "ended", or "flag". */
        val kind: String,
        val text: String,
        val at: Double,
    ) {
        val saidBy: String
            get() = when (kind) {
                "found" -> trf("%s found", ref)
                "assumes" -> trf("%s relies on", ref)
                "changed" -> trf("%s changed", ref)
                "user" -> trf("You told %s", ref)
                "ended" -> trf("%s reported", ref)
                else -> trf("Noticed about %s", ref)
            }
    }

    /** One coordination ledger entry: flag, sent, or proposal (iOS `BotWorkCoordination.Item`). */
    data class CoordinationItem(
        val id: String,
        val kind: Kind,
        val ref: String,
        val refs: List<String>,
        val title: String,
        val at: Double,
        val text: String,
        val with: List<String>,
        val woke: Boolean,
        val state: String,
        val status: String,
        val answer: String,
        val why: List<WhyEntry>,
        val canAnswer: Boolean,
        val canDismiss: Boolean,
        val choices: List<String>,
        val recommended: String,
        val goingAhead: Boolean,
        val chat: String,
        val answersInWords: Boolean,
    ) {
        fun answered(given: BotQuestionAnswer): CoordinationItem = when (given) {
            BotQuestionAnswer.Approve -> copy(status = "approved", canAnswer = false, canDismiss = false)
            BotQuestionAnswer.Decline -> copy(status = "declined", canAnswer = false, canDismiss = false)
            BotQuestionAnswer.Dismiss -> copy(status = "dismissed", canAnswer = false, canDismiss = false)
            is BotQuestionAnswer.Choice -> copy(
                status = "answered",
                answer = given.choice,
                canAnswer = false,
                canDismiss = false,
            )
        }

        fun answered(approved: Boolean): CoordinationItem =
            answered(if (approved) BotQuestionAnswer.Approve else BotQuestionAnswer.Decline)

        val headline: String
            get() = when (kind) {
                Kind.FLAG -> trf("%s may affect %s", ref, with.joinToString(", "))
                Kind.SENT -> trf("Sent to %s", ref)
                Kind.PROPOSAL -> {
                    val about = refs.joinToString(", ")
                    if (about.isEmpty()) tr("Asked you") else trf("Asked you about %s", about)
                }
            }

        val stateText: String?
            get() = when (kind) {
                Kind.FLAG -> if (woke) null else tr("Kept on the board")
                Kind.SENT -> when (state) {
                    "delivered" -> tr("In its chat")
                    "not_arrived" -> tr("Didn’t arrive")
                    else -> tr("Not in its chat yet")
                }
                Kind.PROPOSAL -> when (status) {
                    "approved" -> tr("You approved")
                    "declined" -> tr("You declined")
                    "dismissed" -> tr("You dismissed it")
                    "answered" -> trf("You picked “%s”", answer)
                    else -> if (goingAhead) {
                        if (recommended.isEmpty()) {
                            tr("Going ahead unless you say no")
                        } else {
                            trf("Going ahead with “%s” unless you pick another", recommended)
                        }
                    } else {
                        tr("No answer yet")
                    }
                }
            }

        fun whyCaption(botName: String): String? = when (kind) {
            Kind.FLAG -> tr("What a helper model read while the work ran.")
            Kind.SENT -> trf("What was on %s’s board in the half hour before.", botName)
            Kind.PROPOSAL -> null
        }

        companion object {
            fun parse(element: JsonElement?): CoordinationItem? {
                val row = element as? JsonObject ?: return null
                val id = row.workStr("id") ?: return null
                if (id.isEmpty()) return null
                val kind = Kind.fromWire(row.workStr("kind")) ?: return null
                val at = row.workDouble("at") ?: return null
                val ref = row.workStr("ref").orEmpty()
                val seenRefs = HashSet<String>()
                val listedRefs = row.workStrList("refs").filter { it.isNotEmpty() && seenRefs.add(it) }
                val refs = if (listedRefs.isEmpty()) {
                    if (ref.isEmpty()) emptyList() else listOf(ref)
                } else {
                    listedRefs
                }
                val title = row.workStr("title").orEmpty()
                val text = row.workStr("text").orEmpty()
                val with = row.workStrList("with").filter { it.isNotEmpty() }
                val woke = row.workBool("woke") ?: true
                val state = row.workStr("state").orEmpty()
                val status = row.workStr("status").orEmpty()
                val answer = row.workStr("answer").orEmpty()
                val actions = row.workStrList("actions")
                val seenChoices = HashSet<String>()
                val choices = row.workStrList("choices").filter { it.isNotEmpty() && seenChoices.add(it) }
                val rawRecommended = row.workStr("recommended").orEmpty()
                val recommended = if (rawRecommended in choices) rawRecommended else ""
                val goingAhead = row.workBool("going_ahead") ?: false
                val chat = row.workStr("chat").orEmpty()
                val answersInWords = kind == Kind.PROPOSAL && choices.isEmpty() && "answer" in actions
                val canAnswer = kind == Kind.PROPOSAL && status == "open" && if (choices.isEmpty()) {
                    "approve" in actions && "decline" in actions
                } else {
                    "answer" in actions
                }
                val canDismiss = kind == Kind.PROPOSAL && status == "open" && "dismiss" in actions
                val why = (row["why"] as? JsonArray).orEmpty().mapIndexedNotNull { index, lineEl ->
                    val line = lineEl as? JsonObject ?: return@mapIndexedNotNull null
                    val lineText = line.workStr("text") ?: return@mapIndexedNotNull null
                    if (lineText.isEmpty()) return@mapIndexedNotNull null
                    val lineAt = line.workDouble("at") ?: return@mapIndexedNotNull null
                    WhyEntry(
                        id = index,
                        ref = line.workStr("ref").orEmpty(),
                        title = line.workStr("title").orEmpty(),
                        kind = line.workStr("kind").orEmpty(),
                        text = lineText,
                        at = lineAt,
                    )
                }
                return CoordinationItem(
                    id = id,
                    kind = kind,
                    ref = ref,
                    refs = refs,
                    title = title,
                    at = at,
                    text = text,
                    with = with,
                    woke = woke,
                    state = state,
                    status = status,
                    answer = answer,
                    why = why,
                    canAnswer = canAnswer,
                    canDismiss = canDismiss,
                    choices = choices,
                    recommended = recommended,
                    goingAhead = goingAhead,
                    chat = chat,
                    answersInWords = answersInWords,
                )
            }
        }
    }

    /** Open questions waiting on the user, sorted oldest-first (iOS `BotWorkCoordination.openQuestions`). */
    val openQuestions: List<CoordinationItem>
        get() = items
            .filter { it.canAnswer || (it.answersInWords && it.status == "open") }
            .sortedBy { it.at }

    fun answering(id: String, given: BotQuestionAnswer): BotWorkCoordination =
        copy(items = items.map { if (it.id == id) it.answered(given) else it })

    fun answering(id: String, approved: Boolean): BotWorkCoordination =
        answering(id, if (approved) BotQuestionAnswer.Approve else BotQuestionAnswer.Decline)

    companion object {
        fun parse(element: JsonElement?): BotWorkCoordination? {
            val obj = element as? JsonObject ?: return null
            val mode = obj.workStr("mode") ?: return null
            val items = (obj["items"] as? JsonArray).orEmpty().mapNotNull(CoordinationItem::parse)
            return BotWorkCoordination(mode = mode, items = items)
        }
    }
}

/**
 * One item of a bot's work as its Bot Chat coordinates it (iOS `BotWorkItem`, `BotWorkstreams.swift`).
 */
data class BotWorkItem(
    val ref: String = "",
    val kind: BotWorkKind = BotWorkKind.WORKSTREAM,
    val status: String = "",
    val title: String = "",
    val goal: String = "",
    /** The workstream's own chat stored id; empty for an ask. */
    val sessionId: String = "",
    val result: String = "",
    val error: String = "",
    /** Current tool step while working ("terminal: command: make"). */
    val step: String = "",
    /** The other bot of an ask: the one waited on or the one asking. */
    val otherBot: String = "",
    val checklist: List<BotWorkChecklistItem> = emptyList(),
    val updatedAt: Double = 0.0,
    val isClosed: Boolean = false,
    val closedAt: Double? = null,
    /** "user" or "bot" while resolved. */
    val resolvedBy: String = "",
    val isPinned: Boolean = false,
    val isLeftAlone: Boolean = false,
    val isUncertain: Boolean = false,
    val actions: List<BotWorkAction> = emptyList(),
    val manage: List<BotWorkManageAction> = emptyList(),
    val approval: BotWorkApproval? = null,
    val branch: String = "",
    val room: String = "",
    /** "phone" or "watch" for a voice call's job; empty for the bot's own work. */
    val fromCall: String = "",
    /** "phone" or "watch" for a bot workstream started inside a call; empty otherwise. */
    val startedInCall: String = "",
    /** "controlling", "waiting", or empty. */
    val screen: String = "",
    val screenUsedAt: Double? = null,
    val screenAsk: String = "",
    val awaitedAgentCount: Int = 0,
    val processCount: Int = 0,
    val model: BotWorkModelSpec? = null,
) {
    /** Backwards-compatible legacy enum kept for pre-parity tests (`BotManagementTest`). */
    @Deprecated("Use BotWorkKind", ReplaceWith("BotWorkKind"))
    enum class Kind {
        AskIn,
        AskOut,
        Other,
        ;

        fun toBotWorkKind(): BotWorkKind = when (this) {
            AskIn -> BotWorkKind.ASK_IN
            AskOut -> BotWorkKind.ASK_OUT
            Other -> BotWorkKind.WORKSTREAM
        }
    }

    /** Backwards-compatible constructor kept for pre-parity tests (`BotManagementTest`). */
    @Suppress("DEPRECATION")
    @Deprecated("Use primary constructor with BotWorkKind")
    constructor(
        kind: Kind,
        isClosed: Boolean = false,
        status: String = "",
        otherBot: String = "",
    ) : this(
        ref = "",
        kind = kind.toBotWorkKind(),
        status = status,
        otherBot = otherBot,
        isClosed = isClosed,
    )

    /** The call that started this work, either as a voice job or inside a Bot Chat call. */
    val call: String get() = fromCall.ifEmpty { startedInCall }

    /** True when this row is a voice call's job (kept in Voice Jobs rather than hidden as a workstream). */
    val isVoiceCallJob: Boolean get() = fromCall.isNotEmpty()

    val isWorking: Boolean get() = status == "starting" || status == "running"

    /** Still the bot's or the user's to finish; a screen ask keeps a done row in Active. */
    val isActive: Boolean
        get() = !isClosed && (status in ACTIVE_STATUSES || screenAsk.isNotEmpty())

    /** Waiting on the user: approval, question, restart interruption, or screen ask. */
    val needsYou: Boolean
        get() = kind == BotWorkKind.WORKSTREAM && !isClosed &&
            (status == "needs_you" || status == "interrupted" || screenAsk.isNotEmpty())

    /** What it is doing right now: waiting for delegate agents, else DOING checklist step, else tool step. */
    val doing: String?
        get() {
            if (!isWorking && status != "needs_you") return null
            if (isWorking && awaitedAgentCount > 0) {
                return trf("Waiting for %s background agents", awaitedAgentCount)
            }
            checklist.firstOrNull { it.state == BotWorkChecklistItem.State.DOING }?.let { return it.step }
            return step.ifEmpty { null }
        }

    val doneCount: Int get() = checklist.count { it.state == BotWorkChecklistItem.State.DONE }

    /** Checklist rendered as a plan for a workstream chat's Tasks line; null when empty. */
    val checklistPlan: BotWorkPlan?
        get() {
            if (checklist.isEmpty()) return null
            return BotWorkPlan(
                items = checklist.map { line ->
                    val planStatus = when (line.state) {
                        BotWorkChecklistItem.State.DONE -> BotWorkPlanItem.Status.COMPLETED
                        BotWorkChecklistItem.State.DOING ->
                            if (isClosed) BotWorkPlanItem.Status.PENDING else BotWorkPlanItem.Status.IN_PROGRESS
                        BotWorkChecklistItem.State.TODO -> BotWorkPlanItem.Status.PENDING
                    }
                    BotWorkPlanItem(
                        id = "work-${line.index}",
                        content = line.step,
                        status = planStatus,
                    )
                },
            )
        }

    val shownTitle: String
        get() = when {
            title.isNotEmpty() -> title
            goal.isNotEmpty() -> goal
            else -> ref
        }

    /** Resolved before it finished: reads as "Resolved" instead of the status it was left in. */
    val isResolvedUnfinished: Boolean
        get() = isClosed && status in UNFINISHED_STATUSES

    val statusText: String
        get() {
            if (isResolvedUnfinished) return tr("Resolved")
            if (kind == BotWorkKind.WORKSTREAM && !isClosed && screenAsk.isNotEmpty()) return tr("Needs you")
            return when (kind) {
                BotWorkKind.ASK_OUT -> when (status) {
                    "waiting" -> trf("Waiting on %s", otherBot)
                    "done" -> trf("%s answered", otherBot)
                    else -> statusWord(status)
                }
                BotWorkKind.ASK_IN ->
                    if (status == "done") tr("Answered") else trf("%s asks", otherBot)
                BotWorkKind.WORKSTREAM -> statusWord(status)
            }
        }

    fun canAct(action: BotWorkAction): Boolean = action in actions

    fun canManage(action: BotWorkManageAction): Boolean = action in manage

    companion object {
        private val ACTIVE_STATUSES = setOf("starting", "running", "needs_you", "waiting", "ready", "interrupted")
        private val UNFINISHED_STATUSES = setOf("needs_you", "interrupted", "starting", "running", "waiting")
        private val CALL_SOURCES = setOf("phone", "watch")
        private val SCREEN_STATES = setOf("controlling", "waiting")

        fun statusWord(status: String): String = when (status) {
            "starting" -> tr("Starting")
            "running" -> tr("Working")
            "needs_you" -> tr("Needs you")
            "ready" -> tr("Ready")
            "done" -> tr("Done")
            "failed" -> tr("Failed")
            "stopped" -> tr("Stopped")
            "interrupted" -> tr("Interrupted")
            "waiting" -> tr("Waiting")
            else -> status
        }

        fun parse(element: JsonElement?): BotWorkItem? {
            val row = element as? JsonObject ?: return null
            val ref = row.workStr("ref") ?: return null
            if (ref.isEmpty()) return null
            val kind = BotWorkKind.fromWire(row.workStr("kind")) ?: return null
            val status = row.workStr("status").orEmpty()
            val title = row.workStr("title")?.trim().orEmpty()
            val goal = row.workStr("goal").orEmpty()
            val sessionId = row.workStr("session_id")?.trim().orEmpty()
            val result = row.workStr("result").orEmpty()
            val error = row.workStr("error").orEmpty()
            val step = row.workStr("step").orEmpty()
            val otherBot = row.workStr("bot").orEmpty()
            val checklist = (row["checklist"] as? JsonArray).orEmpty().mapIndexedNotNull { index, lineEl ->
                val line = lineEl as? JsonObject ?: return@mapIndexedNotNull null
                val text = line.workStr("step") ?: return@mapIndexedNotNull null
                if (text.isEmpty()) return@mapIndexedNotNull null
                val state = BotWorkChecklistItem.State.fromWire(line.workStr("state")) ?: BotWorkChecklistItem.State.TODO
                BotWorkChecklistItem(index = index, step = text, state = state)
            }
            val updatedAt = row.workDouble("updated_at") ?: 0.0
            val isClosed = row.workBool("closed") ?: false
            val rawClosedAt = row.workDouble("closed_at") ?: 0.0
            val closedAt = if (rawClosedAt > 0.0) rawClosedAt else null
            val resolvedBy = row.workStr("resolved_by").orEmpty()
            val isPinned = row.workBool("pinned") ?: false
            val isLeftAlone = row.workBool("left_alone") ?: false
            val isUncertain = row.workBool("uncertain") ?: false
            val branch = row.workStr("branch")?.trim().orEmpty()
            val rawFromCall = row.workStr("from_call").orEmpty()
            val fromCall = if (rawFromCall in CALL_SOURCES) rawFromCall else ""
            val rawCall = row.workStr("call").orEmpty()
            val startedInCall = if (fromCall.isEmpty() && rawCall in CALL_SOURCES) rawCall else ""
            val rawScreen = row.workStr("screen").orEmpty()
            val screen = if (rawScreen in SCREEN_STATES) rawScreen else ""
            val rawScreenUsedAt = row.workDouble("screen_used_at") ?: 0.0
            val screenUsedAt = if (rawScreenUsedAt > 0.0) rawScreenUsedAt else null
            val screenAsk = row.workStr("screen_ask")?.trim().orEmpty()
            val isWorkstream = kind == BotWorkKind.WORKSTREAM
            val awaitedAgentCount = if (isWorkstream) maxOf(0, row.workInt("agents") ?: 0) else 0
            val processCount = if (isWorkstream) maxOf(0, row.workInt("processes") ?: 0) else 0
            val model = if (isWorkstream) {
                BotWorkModelSpec.parse(row["model"])?.takeIf { !it.followsBotChat }
            } else {
                null
            }
            val room = if (isWorkstream) row.workStr("room")?.trim().orEmpty() else ""
            val actions = row.workStrList("actions").mapNotNull(BotWorkAction::fromWire)
            val manage = row.workStrList("manage").mapNotNull(BotWorkManageAction::fromWire)
            val approval = BotWorkApproval.parse(row["approval"])
            return BotWorkItem(
                ref = ref,
                kind = kind,
                status = status,
                title = title,
                goal = goal,
                sessionId = sessionId,
                result = result,
                error = error,
                step = step,
                otherBot = otherBot,
                checklist = checklist,
                updatedAt = updatedAt,
                isClosed = isClosed,
                closedAt = closedAt,
                resolvedBy = resolvedBy,
                isPinned = isPinned,
                isLeftAlone = isLeftAlone,
                isUncertain = isUncertain,
                actions = actions,
                manage = manage,
                approval = approval,
                branch = branch,
                room = room,
                fromCall = fromCall,
                startedInCall = startedInCall,
                screen = screen,
                screenUsedAt = screenUsedAt,
                screenAsk = screenAsk,
                awaitedAgentCount = awaitedAgentCount,
                processCount = processCount,
                model = model,
            )
        }
    }
}

/** Sections displayed by the Work panel (iOS `BotWorkPanel` grouping). */
data class BotWorkSections(
    val openQuestions: List<BotWorkCoordination.CoordinationItem>,
    val pinned: List<BotWorkItem>,
    val active: List<BotWorkItem>,
    val recent: List<BotWorkItem>,
)

/**
 * One bot's work as the plugin last listed it (iOS `BotWorkSnapshot`, `BotWorkstreams.swift`).
 */
data class BotWorkSnapshot(
    val profile: String = "",
    val botName: String = "",
    val policy: String = "off",
    val isOn: Boolean = policy != "off",
    val workingCount: Int = 0,
    /** Workstreams waiting on the user PLUS open coordination questions (`rawNeedsYouCount + questionCount`). */
    val needsYouCount: Int = 0,
    val questionCount: Int = 0,
    /** Workstreams waiting on the user, excluding coordination questions (`counts.needs_you`). */
    val rawNeedsYouCount: Int = (needsYouCount - questionCount).coerceAtLeast(0),
    val readyCount: Int = 0,
    val backgroundCount: Int = 0,
    val resolvedCount: Int = 0,
    val knownSessionIds: Set<String> = emptySet(),
    val botChatAgentCount: Int = 0,
    val screen: BotScreenUse? = null,
    val coordination: BotWorkCoordination? = null,
    val items: List<BotWorkItem> = emptyList(),
    /** True when hydrated from the offline device cache before a live read completes. */
    val isKept: Boolean = false,
) {
    val policyEnum: BotWorkPolicy? get() = BotWorkPolicy.fromWire(policy)

    val openQuestions: List<BotWorkCoordination.CoordinationItem>
        get() = coordination?.openQuestions.orEmpty()

    val pinned: List<BotWorkItem>
        get() = items.filter { it.isPinned }

    /** Active non-pinned rows with [BotWorkItem.needsYou] items first, preserving relative order. */
    val active: List<BotWorkItem>
        get() {
            val shown = items.filter { it.isActive && !it.isPinned }
            return shown.filter { it.needsYou } + shown.filter { !it.needsYou }
        }

    val recent: List<BotWorkItem>
        get() = items.filter { !it.isActive && !it.isPinned }

    val sections: BotWorkSections
        get() = BotWorkSections(
            openQuestions = openQuestions,
            pinned = pinned,
            active = active,
            recent = recent,
        )

    /**
     * Every workstream's chat session id so lists and search leave them to the bot.
     * Excludes voice call jobs (`fromCall` non-empty), which stay in Voice Jobs.
     */
    val sessionIds: Set<String>
        get() {
            val own = items.mapNotNull { item ->
                if (item.kind == BotWorkKind.WORKSTREAM && item.fromCall.isEmpty() && item.sessionId.isNotEmpty()) {
                    item.sessionId
                } else {
                    null
                }
            }
            return own.toSet() + knownSessionIds
        }

    /** Backwards-compatible alias for [sessionIds] used by `BotsViewModel` and `BotLiveStatusTest`. */
    val workstreamSessionIds: Set<String> get() = sessionIds

    /** The workstream a chat belongs to; excludes voice call jobs. */
    fun item(forSession: Set<String>): BotWorkItem? =
        items.firstOrNull {
            it.kind == BotWorkKind.WORKSTREAM && it.fromCall.isEmpty() && it.sessionId in forSession
        }

    fun item(forSession: String): BotWorkItem? =
        if (forSession.isEmpty()) null else item(setOf(forSession))

    /** The words under a Bot Chat's title ("2 working · 1 needs you"), or null when there is no work to show. */
    val stripText: String?
        get() {
            val parts = mutableListOf<String>()
            if (workingCount > 0) parts += trf("%s working", workingCount)
            if (needsYouCount > 0) parts += trf("%s needs you", needsYouCount)
            if (readyCount > 0) parts += trf("%s ready", readyCount)
            if (parts.isEmpty() && (items.isNotEmpty() || resolvedCount > 0 || backgroundCount > 0)) {
                return tr("Work (workstreams)", fallback = "Work")
            }
            return if (parts.isEmpty()) null else parts.joinToString(" · ")
        }

    /** Optimistically replaces one row after an action, moving counts immediately as the plugin counts them. */
    fun replacing(item: BotWorkItem): BotWorkSnapshot {
        val index = items.indexOfFirst { it.ref == item.ref }
        if (index < 0) return this
        val old = items[index]
        if (item.isClosed) {
            val nextItems = items.toMutableList().apply { removeAt(index) }
            val nextResolved = resolvedCount + if (old.isClosed) 0 else 1
            return copy(
                items = nextItems,
                resolvedCount = nextResolved,
            ).adjustingCounts(old, sign = -1)
        }
        val nextItems = items.toMutableList().apply { this[index] = item }
        val deltaWorking = countFor(item, "working") - countFor(old, "working")
        val deltaNeedsYou = countFor(item, "needs_you") - countFor(old, "needs_you")
        val deltaReady = countFor(item, "ready") - countFor(old, "ready")
        return copy(
            items = nextItems,
            workingCount = maxOf(0, workingCount + deltaWorking),
            needsYouCount = maxOf(0, needsYouCount + deltaNeedsYou),
            rawNeedsYouCount = maxOf(0, rawNeedsYouCount + deltaNeedsYou),
            readyCount = maxOf(0, readyCount + deltaReady),
        )
    }

    /** Optimistically inserts a reopened row from Resolved back at the top. */
    fun reopening(item: BotWorkItem): BotWorkSnapshot {
        if (item.isClosed || items.any { it.ref == item.ref }) return replacing(item)
        val nextItems = listOf(item) + items
        return copy(
            items = nextItems,
            resolvedCount = maxOf(0, resolvedCount - 1),
        ).adjustingCounts(item, sign = 1)
    }

    /** Optimistically records the user's answer or dismissal on a coordination question. */
    fun answering(id: String, given: BotQuestionAnswer): BotWorkSnapshot {
        val coord = coordination ?: return this
        val eligible = coord.items.any { item ->
            item.id == id && if (given == BotQuestionAnswer.Dismiss) item.canDismiss else item.canAnswer
        }
        if (!eligible) return this
        val nextCoord = coord.answering(id, given)
        return if (questionCount > 0) {
            copy(
                coordination = nextCoord,
                questionCount = questionCount - 1,
                needsYouCount = maxOf(0, needsYouCount - 1),
            )
        } else {
            copy(coordination = nextCoord)
        }
    }

    fun answering(id: String, approved: Boolean): BotWorkSnapshot =
        answering(id, if (approved) BotQuestionAnswer.Approve else BotQuestionAnswer.Decline)

    private fun adjustingCounts(item: BotWorkItem, sign: Int): BotWorkSnapshot {
        val deltaNeedsYou = sign * countFor(item, "needs_you")
        return copy(
            workingCount = maxOf(0, workingCount + sign * countFor(item, "working")),
            needsYouCount = maxOf(0, needsYouCount + deltaNeedsYou),
            rawNeedsYouCount = maxOf(0, rawNeedsYouCount + deltaNeedsYou),
            readyCount = maxOf(0, readyCount + sign * countFor(item, "ready")),
        )
    }

    companion object {
        private fun countFor(item: BotWorkItem, bucket: String): Int {
            if (item.kind != BotWorkKind.WORKSTREAM || item.isClosed) return 0
            return when (bucket) {
                "working" -> if (item.status == "starting" || item.status == "running") 1 else 0
                "needs_you" -> if (item.needsYou) 1 else 0
                else -> if (item.status == "ready" && !item.needsYou) 1 else 0
            }
        }

        fun parse(response: JsonObject, profile: String = ""): BotWorkSnapshot? {
            if (response.workBool("ok") != true) return null
            val rows = response["work"] as? JsonArray ?: return null
            val policy = response.workStr("policy") ?: "off"
            val botName = response.workStr("bot") ?: profile
            val items = rows.mapNotNull(BotWorkItem::parse)
            val counts = response["counts"] as? JsonObject
            val workingCount = counts?.workInt("working") ?: 0
            val questionCount = maxOf(0, counts?.workInt("questions") ?: 0)
            val rawNeedsYouCount = counts?.workInt("needs_you") ?: 0
            val needsYouCount = rawNeedsYouCount + questionCount
            val readyCount = counts?.workInt("ready") ?: 0
            val backgroundCount = maxOf(0, counts?.workInt("background") ?: 0)
            val resolvedCount = response.workInt("resolved_count") ?: 0
            val knownSessionIds = response.workStrList("workstream_sessions").filter { it.isNotEmpty() }.toSet()
            val screen = BotScreenUse.parse(response["screen"])
            val coordination = BotWorkCoordination.parse(response["coordination"])
            val botChatAgentCount = maxOf(0, response.workInt("bot_chat_agents") ?: 0)
            return BotWorkSnapshot(
                profile = profile,
                botName = botName,
                policy = policy,
                isOn = policy != "off",
                workingCount = workingCount,
                needsYouCount = needsYouCount,
                questionCount = questionCount,
                rawNeedsYouCount = rawNeedsYouCount,
                readyCount = readyCount,
                backgroundCount = backgroundCount,
                resolvedCount = resolvedCount,
                knownSessionIds = knownSessionIds,
                botChatAgentCount = botChatAgentCount,
                screen = screen,
                coordination = coordination,
                items = items,
            )
        }
    }
}

/** One bot's paginated Resolved list (iOS `BotWorkStore.ResolvedList`). */
data class BotWorkResolvedList(
    val items: List<BotWorkItem> = emptyList(),
    val hasMore: Boolean = false,
    val isLoading: Boolean = false,
    val failed: Boolean = false,
) {
    /** Cursor for the next page: the oldest non-null `closedAt` shown, matching iOS. */
    val nextBefore: Double?
        get() = items.mapNotNull { it.closedAt }.minOrNull()
}

/** Polling cadence for the Work strip and Work panel (iOS `BotWorkRefresh`). */
object BotWorkRefresh {
    const val BUSY_MS: Long = 5_000L
    const val IDLE_MS: Long = 20_000L

    fun shouldPollFast(snapshot: BotWorkSnapshot?): Boolean =
        (snapshot?.workingCount ?: 0) > 0 || (snapshot?.items?.any { it.status == "starting" } == true)

    fun intervalMs(snapshot: BotWorkSnapshot?): Long =
        if (shouldPollFast(snapshot)) BUSY_MS else IDLE_MS
}

/**
 * Pure presentation model for work rows and strip summaries (iOS `BotWorkLook` in `BotWorkViews.swift`).
 */
object BotWorkLook {
    enum class Tone { ORANGE, RED, GREEN, BLUE, SECONDARY }

    enum class Icon {
        ARCHIVE,
        DISPLAY,
        EXCLAMATION,
        CROSS,
        CHECKMARK,
        STOP,
        HOURGLASS,
        WORKING,
        CIRCLE,
    }

    fun tone(item: BotWorkItem): Tone {
        if (item.isResolvedUnfinished) return Tone.SECONDARY
        if (item.screenAsk.isNotEmpty() && !item.isClosed) return Tone.ORANGE
        return when (item.status) {
            "needs_you", "interrupted" -> Tone.ORANGE
            "failed" -> Tone.RED
            "ready" -> Tone.GREEN
            "starting", "running", "waiting" -> Tone.BLUE
            else -> Tone.SECONDARY
        }
    }

    fun icon(item: BotWorkItem): Icon {
        if (item.isResolvedUnfinished) return Icon.ARCHIVE
        if (item.screenAsk.isNotEmpty() && !item.isClosed) return Icon.DISPLAY
        return when (item.status) {
            "needs_you", "interrupted" -> Icon.EXCLAMATION
            "failed" -> Icon.CROSS
            "ready", "done" -> Icon.CHECKMARK
            "stopped" -> Icon.STOP
            "waiting" -> Icon.HOURGLASS
            "starting", "running" -> Icon.WORKING
            else -> Icon.CIRCLE
        }
    }

    /** True when the row renders the animated working orb rather than a static icon. */
    fun drawsOrb(item: BotWorkItem): Boolean = icon(item) == Icon.WORKING

    fun label(item: BotWorkItem): String = item.statusText

    /**
     * Line under a work row's title (exact priority chain from iOS `BotWorkLook.subtitle`):
     * resolved unfinished -> resolved by bot/you -> screen ask -> needs_you (doing/error/status) ->
     * doing -> needsYou+error -> error (non-done) -> statusText.
     */
    fun subtitle(item: BotWorkItem, botName: String): String {
        if (item.isResolvedUnfinished) return item.statusText
        if (item.isClosed) {
            return if (item.resolvedBy == "bot") {
                trf("%s · resolved by %s", item.statusText, botName)
            } else {
                trf("%s · resolved by you", item.statusText)
            }
        }
        if (item.screenAsk.isNotEmpty()) {
            return trf("Needs you on the screen · %s", item.screenAsk)
        }
        if (item.status == "needs_you") {
            item.doing?.let { return trf("Needs you · %s", it) }
            if (item.error.isNotEmpty()) return trf("Needs you · %s", item.error)
            return item.statusText
        }
        item.doing?.let { return it }
        if (item.needsYou && item.error.isNotEmpty()) {
            return trf("Needs you · %s", item.error)
        }
        if (item.error.isNotEmpty() && item.status != "done") {
            return "${item.statusText} · ${item.error}"
        }
        return item.statusText
    }

    fun stripText(snapshot: BotWorkSnapshot): String? = snapshot.stripText

    /**
     * Compact relative time label for work row timestamps (`"now"`, `"5m"`, `"3h"`, `"2d"`).
     * Accepts Unix seconds or milliseconds.
     */
    fun relativeTime(timestamp: Double, nowSeconds: Double): String {
        if (!timestamp.isFinite() || timestamp <= 0.0) return ""
        val tsSeconds = if (timestamp > 1_000_000_000_000.0) timestamp / 1000.0 else timestamp
        val delta = maxOf(0.0, nowSeconds - tsSeconds)
        return when {
            delta < 60.0 -> tr("now")
            delta < 3_600.0 -> "${floor(delta / 60.0).toLong()}m"
            delta < 86_400.0 -> "${floor(delta / 3_600.0).toLong()}h"
            else -> "${floor(delta / 86_400.0).toLong()}d"
        }
    }

    /** Formats a count of running background processes for a workstream card. */
    fun backgroundProcessesLabel(count: Int): String =
        trf("%s background processes running", abs(count))
}

internal val EMPTY_JSON_OBJECT: JsonObject = JsonObject(emptyMap())

internal fun JsonObject.workStr(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

internal fun JsonObject.workBool(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

internal fun JsonObject.workInt(key: String): Int? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

internal fun JsonObject.workDouble(key: String): Double? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it.isFinite() }

internal fun JsonObject.workStrList(key: String): List<String> =
    (this[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }
