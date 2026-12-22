package app.conduit.android.push

import app.conduit.android.data.AppStrings
import app.conduit.android.data.BotLiveStatus
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.proto.StreamEvent
import kotlin.math.roundToInt

/** Coarse phase of a running or finished Hermes turn (iOS `HermesTurnPhase`). */
enum class TurnPhase {
    THINKING, WRITING, TOOL, APPROVAL, INPUT, DONE, FAILED, STOPPED;

    val raw: String get() = name.lowercase()
    val isFinished: Boolean get() = this == DONE || this == FAILED || this == STOPPED
    val waitsOnUser: Boolean get() = this == APPROVAL || this == INPUT

    companion object {
        fun fromRaw(raw: String?): TurnPhase = entries.firstOrNull { it.raw == raw } ?: THINKING
    }
}

/** Coarse tool category shown in the turn-progress notification (iOS `HermesToolCategory`). */
enum class ToolCategory {
    TOOL, TERMINAL, CODE, FILES, WEB, BROWSER, AGENTS, MEMORY, IMAGES, AUDIO,
    PLANNING, SCHEDULE, MESSAGES, SKILLS, CONNECTOR, PHONE, HOME;

    val raw: String get() = name.lowercase()

    companion object {
        fun fromToolName(name: String): ToolCategory = when (val n = name.trim().lowercase()) {
            "terminal", "process" -> TERMINAL
            "execute_code" -> CODE
            "read_file", "write_file", "patch", "search_files" -> FILES
            "delegate_task" -> AGENTS
            "memory", "session_search" -> MEMORY
            "vision_analyze", "image_generate" -> IMAGES
            "text_to_speech" -> AUDIO
            "todo" -> PLANNING
            "cronjob" -> SCHEDULE
            "send_message", "message_agent" -> MESSAGES
            // The user's computer, not the phone (Control from Hermes).
            "conduit_user_computer" -> TOOL
            else -> when {
                n.startsWith("browser_") -> BROWSER
                n.startsWith("mcp_") -> CONNECTOR
                n.startsWith("conduit_") -> PHONE
                n.startsWith("ha_") -> HOME
                n.startsWith("web_") -> WEB
                n.startsWith("skill") -> SKILLS
                else -> TOOL
            }
        }

        fun fromRaw(raw: String?): ToolCategory? = entries.firstOrNull { it.raw == raw }
    }
}

/** Static identity and routing attributes for a tracked turn notification. */
data class TurnProgressAttributes(
    val chatTitle: String,
    val startedAtMs: Long,
    val linkSessionId: String,
    val sessionIds: Set<String>,
    val profile: String?,
    val profileName: String?,
    val dashboardId: String?,
)

/** Dynamic state rendered in the ongoing turn-progress notification. */
data class TurnProgressState(
    val phase: TurnPhase = TurnPhase.THINKING,
    val tool: ToolCategory? = null,
    val tools: Int = 0,
    val contextPercent: Int? = null,
    val endedAtMs: Long? = null,
)

/** Pure stream-to-phase reducer and `session.active_list` absence reconciler (iOS `LiveTurnProgress`). */
object LiveTurnProgressReducer {
    const val IDLE_SIGNAL_GRACE_MS = 5_000L
    const val REGISTRY_GRACE_MS = 30_000L
    const val REGISTRY_ABSENCE_SPAN_MS = 8_000L
    const val STALE_AFTER_MS = 15 * 60_000L
    const val DISMISS_AFTER_END_MS = 5 * 60_000L

    /** Returns the updated state after [event], or null when nothing shown changes. */
    fun apply(event: StreamEvent, state: TurnProgressState, nowMs: Long): TurnProgressState? {
        val next = when (event) {
            is StreamEvent.MessageStart, is StreamEvent.ReasoningDelta, is StreamEvent.ToolComplete ->
                state.copy(phase = TurnPhase.THINKING, tool = null)
            is StreamEvent.MessageDelta -> state.copy(phase = TurnPhase.WRITING, tool = null)
            is StreamEvent.ToolStart -> if (event.name.trim().equals("clarify", ignoreCase = true)) {
                state.copy(phase = TurnPhase.INPUT, tool = null)
            } else {
                state.copy(phase = TurnPhase.TOOL, tool = ToolCategory.fromToolName(event.name), tools = state.tools + 1)
            }
            is StreamEvent.ApprovalRequest -> state.copy(phase = TurnPhase.APPROVAL, tool = null)
            is StreamEvent.ClarifyRequest, is StreamEvent.InputPromptRequest ->
                state.copy(phase = TurnPhase.INPUT, tool = null)
            is StreamEvent.ApprovalWithdrawn, is StreamEvent.ClarifyExpired, is StreamEvent.InputPromptExpired ->
                if (state.phase.waitsOnUser) state.copy(phase = TurnPhase.THINKING, tool = null) else state
            // A connect card waits on the user until it settles.
            is StreamEvent.Connection -> when {
                !event.activity.settled -> state.copy(phase = TurnPhase.INPUT, tool = null)
                state.phase.waitsOnUser -> state.copy(phase = TurnPhase.THINKING, tool = null)
                else -> state
            }
            is StreamEvent.ContextUpdated -> clampPercent(event.percent)?.let { state.copy(contextPercent = it) } ?: state
            is StreamEvent.UsageTick -> event.context?.percent?.let(::clampPercent)?.let { state.copy(contextPercent = it) } ?: state
            is StreamEvent.MessageComplete -> return finished(state, TurnPhase.DONE, nowMs)
            is StreamEvent.Error -> return finished(state, TurnPhase.FAILED, nowMs)
            is StreamEvent.Interrupted -> return finished(state, TurnPhase.STOPPED, nowMs)
            is StreamEvent.Busy, is StreamEvent.Running -> {
                val active = (event as? StreamEvent.Busy)?.busy ?: (event as StreamEvent.Running).running
                return if (active || state.phase.waitsOnUser) null else finished(state, TurnPhase.DONE, nowMs)
            }
            else -> return null
        }
        return if (next == state) null else next
    }

    fun finished(state: TurnProgressState, phase: TurnPhase, nowMs: Long?): TurnProgressState =
        state.copy(phase = phase, tool = null, endedAtMs = nowMs)

    /**
     * Slices buffered pre-accept events from the last [StreamEvent.MessageStart] onward,
     * preserving a pre-`MessageStart` [StreamEvent.Error] or [StreamEvent.Interrupted] so
     * immediate failures during `prompt.submit` never leave an ongoing notification stuck.
     */
    fun newTurnEvents(events: List<StreamEvent>): List<StreamEvent> {
        val start = events.indexOfLast { it is StreamEvent.MessageStart }
        if (start >= 0) return events.subList(start, events.size)
        val terminal = events.indexOfLast { it is StreamEvent.Error || it is StreamEvent.Interrupted }
        return if (terminal >= 0) listOf(events[terminal]) else emptyList()
    }

    /** Extracts live (non-idle) runtime and stored session IDs from `session.active_list` rows. */
    fun liveSessionIds(rows: List<BotLiveStatus.Row>): Set<String> =
        rows.filterNot { it.status.equals("idle", ignoreCase = true) }.flatMap { it.ids }.toSet()

    enum class RegistryVerdict { RUNNING, ABSENT, UNKNOWN }

    fun registryVerdict(
        attributes: TurnProgressAttributes,
        state: TurnProgressState,
        liveSessionIds: Set<String>,
        profile: String,
        dashboardId: String?,
        nowMs: Long,
        graceMs: Long = REGISTRY_GRACE_MS,
    ): RegistryVerdict = when {
        state.phase.isFinished -> RegistryVerdict.UNKNOWN
        attributes.dashboardId != null && attributes.dashboardId != dashboardId -> RegistryVerdict.UNKNOWN
        attributes.profile != null && !attributes.profile.trim().equals(profile.trim(), ignoreCase = true) -> RegistryVerdict.UNKNOWN
        attributes.sessionIds.any { it in liveSessionIds } -> RegistryVerdict.RUNNING
        nowMs - attributes.startedAtMs >= graceMs -> RegistryVerdict.ABSENT
        else -> RegistryVerdict.UNKNOWN
    }

    /** Two-strike absence tracker across [REGISTRY_ABSENCE_SPAN_MS] (expires after [STALE_SPANS] spans). */
    class RegistryAbsences {
        enum class Outcome { NONE, STARTED, OVER }

        private val since = HashMap<String, Long>()

        fun record(verdict: RegistryVerdict, id: String, nowMs: Long, spanMs: Long = REGISTRY_ABSENCE_SPAN_MS): Outcome =
            when (verdict) {
                RegistryVerdict.UNKNOWN -> Outcome.NONE
                RegistryVerdict.RUNNING -> { since.remove(id); Outcome.NONE }
                RegistryVerdict.ABSENT -> {
                    val first = since[id]
                    when {
                        first == null || nowMs - first > spanMs * STALE_SPANS -> { since[id] = nowMs; Outcome.STARTED }
                        nowMs - first >= spanMs -> Outcome.OVER
                        else -> Outcome.NONE
                    }
                }
            }

        fun forget(id: String) { since.remove(id) }

        companion object { const val STALE_SPANS = 4L }
    }

    private fun clampPercent(value: Double): Int? =
        if (value.isFinite()) value.coerceIn(0.0, 100.0).roundToInt() else null
}

/** Per-turn update throttle with urgent bypass and overdue drop (iOS `LiveActivityUpdateThrottle`). */
class LiveTurnUpdateThrottle(
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
    private val overdueAfterMs: Long = DEFAULT_OVERDUE_AFTER_MS,
) {
    sealed interface Decision {
        data object Now : Decision
        data class At(val dueMs: Long) : Decision
    }

    private val sent = HashMap<String, Pair<TurnProgressState, Long>>()
    private val held = HashMap<String, TurnProgressState>()

    fun started(id: String, state: TurnProgressState, nowMs: Long) {
        sent[id] = state to nowMs
        held.remove(id)
    }

    fun offer(state: TurnProgressState, id: String, nowMs: Long): Decision {
        val last = sent[id]
        if (last == null || nowMs >= last.second + intervalMs || isUrgent(last.first, state)) {
            started(id, state, nowMs)
            return Decision.Now
        }
        held[id] = state
        return Decision.At(last.second + intervalMs)
    }

    fun due(id: String, nowMs: Long): TurnProgressState? {
        val state = held.remove(id) ?: return null
        val lastAt = sent[id]?.second
        if (lastAt != null && nowMs - lastAt > intervalMs + overdueAfterMs) return null
        sent[id] = state to nowMs
        return state
    }

    fun holds(id: String): Boolean = id in held

    fun forget(id: String) {
        sent.remove(id)
        held.remove(id)
    }

    companion object {
        const val DEFAULT_INTERVAL_MS = 2_000L
        const val DEFAULT_OVERDUE_AFTER_MS = 4_000L

        fun isUrgent(from: TurnProgressState, to: TurnProgressState): Boolean =
            from.phase.waitsOnUser != to.phase.waitsOnUser || to.phase.isFinished
    }
}

/** Pure notification fields produced by [LiveTurnCopy.format] for JVM and Robolectric tests. */
data class RenderedTurnNotification(
    val title: String,
    val text: String?,
    val subText: String,
    val actionLabel: String?,
    val progressPercent: Int?,
    val indeterminate: Boolean,
    val ongoing: Boolean,
    val showChronometer: Boolean,
)

/** Localized copy and privacy formatting for turn-progress notifications (iOS `HermesTurnCopy`). */
object LiveTurnCopy {
    fun status(state: TurnProgressState): String = when (state.phase) {
        TurnPhase.THINKING -> tr("Thinking")
        TurnPhase.WRITING -> tr("Writing")
        TurnPhase.APPROVAL -> tr("Waiting for your approval")
        TurnPhase.INPUT -> tr("Waiting for your answer")
        TurnPhase.DONE -> tr("Finished")
        TurnPhase.FAILED -> tr("Turn failed")
        TurnPhase.STOPPED -> tr("Stopped")
        TurnPhase.TOOL -> toolLabel(state.tool ?: ToolCategory.TOOL)
    }

    fun toolLabel(category: ToolCategory): String = when (category) {
        ToolCategory.TOOL -> tr("Using a tool")
        ToolCategory.TERMINAL -> tr("Running a command")
        ToolCategory.CODE -> tr("Running code")
        ToolCategory.FILES -> tr("Working with files")
        ToolCategory.WEB -> tr("Searching the web")
        ToolCategory.BROWSER -> tr("Using the browser")
        ToolCategory.AGENTS -> tr("Working with subagents")
        ToolCategory.MEMORY -> tr("Checking memory")
        ToolCategory.IMAGES -> tr("Working with images")
        ToolCategory.AUDIO -> tr("Making audio")
        ToolCategory.PLANNING -> tr("Planning")
        ToolCategory.SCHEDULE -> tr("Scheduling")
        ToolCategory.MESSAGES -> tr("Sending a message")
        ToolCategory.SKILLS -> tr("Using a skill")
        ToolCategory.CONNECTOR -> tr("Using a connector")
        ToolCategory.PHONE -> tr("Using your phone")
        ToolCategory.HOME -> tr("Using your smart home")
    }

    fun format(
        attributes: TurnProgressAttributes,
        state: TurnProgressState,
        detail: NotificationDetail,
    ): RenderedTurnNotification {
        val subText = if (detail == NotificationDetail.Generic) {
            "Hermes"
        } else {
            val bot = attributes.profileName.clean()
            val chat = attributes.chatTitle.clean()
            when {
                bot != null && chat != null && !bot.equals(chat, ignoreCase = true) -> "$bot · $chat"
                else -> chat ?: bot ?: "Hermes"
            }
        }
        val footer = buildList {
            if (state.tools > 0) {
                add(if (state.tools == 1 && AppStrings.pluralResolver == null) "1 tool" else trf("%s tools", state.tools))
            }
            state.contextPercent?.let { add(trf("Context %s", "${it.coerceIn(0, 100)}%")) }
        }.takeIf { it.isNotEmpty() }?.joinToString(" · ")
        val ongoing = !state.phase.isFinished
        val progress = if (ongoing) state.contextPercent?.coerceIn(0, 100) else null
        return RenderedTurnNotification(
            title = status(state),
            text = footer,
            subText = subText,
            actionLabel = when (state.phase) {
                TurnPhase.APPROVAL -> tr("Review")
                TurnPhase.INPUT -> tr("Open chat")
                else -> null
            },
            progressPercent = progress,
            indeterminate = ongoing && progress == null,
            ongoing = ongoing,
            showChronometer = ongoing,
        )
    }
}
