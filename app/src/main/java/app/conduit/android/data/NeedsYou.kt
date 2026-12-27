package app.conduit.android.data

import app.conduit.android.push.DashboardRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/** Kind of a row in `GET /api/plugins/conduit_push/waiting` (iOS `NeedsYouItem.Kind`). */
enum class NeedsYouKind(val wire: String) {
    APPROVAL("approval"),
    QUESTION("question"),

    /**
     * A workstream waiting on the user with no approval or question in its chat (notifier 0.230.0):
     * cut off, or asking for the screen.
     */
    WORKSTREAM("workstream"),
    ;

    companion object {
        fun fromWire(raw: String?): NeedsYouKind? = when (raw) {
            "approval" -> APPROVAL
            "question" -> QUESTION
            "workstream" -> WORKSTREAM
            else -> null
        }
    }
}

/** Why a workstream waits on its own (`kind == NeedsYouKind.WORKSTREAM`, iOS `NeedsYouItem.WorkWait`). */
enum class NeedsYouWorkWait(val wire: String) {
    INTERRUPTED("interrupted"),
    SCREEN("screen"),
    NEEDS_YOU("needs_you"),
    ;

    val label: String
        get() = when (this) {
            INTERRUPTED -> tr("Cut off before it finished")
            SCREEN -> tr("Needs you on its screen")
            NEEDS_YOU -> tr("Needs you")
        }

    companion object {
        fun fromWire(raw: String?): NeedsYouWorkWait? = when (raw) {
            "interrupted" -> INTERRUPTED
            "screen" -> SCREEN
            "needs_you" -> NEEDS_YOU
            else -> null
        }

        fun labelFor(wait: NeedsYouWorkWait?): String = (wait ?: NEEDS_YOU).label
    }
}

/**
 * One chat or workstream Hermes waits on the user in, as `GET /api/plugins/conduit_push/waiting`
 * lists it (iOS `NeedsYouItem` in `Conduit/Services/NeedsYou.swift`).
 */
data class NeedsYouItem(
    /** The plugin's id for this wait (`asked-<id>` for `questions[]` rows). */
    val waitId: String,
    /** The profile whose list named it. */
    val profile: String,
    val kind: NeedsYouKind,
    /** The session ids the chat goes by (stored id first, then runtime id). */
    val sessionIds: List<String>,
    /** The chat's title when the plugin could read it; empty otherwise. */
    val title: String = "",
    /** An approval's description, a question's text, or a workstream's summary. */
    val summary: String = "",
    /** How many questions a batch holds; 0 for an approval. */
    val questions: Int = 0,
    /** Unix seconds when the wait began; [DISTANT_PAST] when omitted by host. */
    val since: Double = DISTANT_PAST,
    /** Group room id when the wait is in a hosted group room; null for a regular chat. */
    val roomId: String? = null,
    /** Optional saved dashboard id for multi-dashboard attribution. */
    val dashboardId: String? = null,
    /** Relay gateway id the profile pairs through (for sealed decision answers). */
    val relayGatewayId: String? = null,
    /**
     * A question the bot asked that waits past its turn (`work_propose`, or a timed-out `clarify`
     * kept open; notifier 0.189.0+). Non-null only for items parsed from `questions[]`.
     */
    val asked: BotWorkCoordination.CoordinationItem? = null,
    /** Workstream ref (e.g. `"W3"`) when the wait belongs to a workstream (notifier 0.230.0). */
    val work: String? = null,
    /**
     * Why a workstream waits on its own; null for approvals, questions, and unknown future reasons
     * (unknown reasons still display as `"Needs you"` so the list matches the bot portrait count).
     */
    val workWait: NeedsYouWorkWait? = null,
) {
    /**
     * Whether opening this chat should scroll to an inline decision card:
     * false for questions asked past their turn (`asked != null`) and workstreams waiting on
     * their own (`kind == WORKSTREAM`), whose workstream bar or Work panel handles them.
     */
    val revealsCard: Boolean
        get() = asked == null && kind != NeedsYouKind.WORKSTREAM

    /** Whether the host sent a valid timestamp. */
    val hasTimestamp: Boolean
        get() = since > DISTANT_PAST

    /** Key unique on one Hermes host (`profile + waitId`). */
    val hostKey: String
        get() = "$profile\u001F$waitId"

    /** Stable list item identity, scoped by [dashboardId] when set. */
    val id: String
        get() = dashboardId?.let { "$it\u001F$hostKey" } ?: hostKey

    /** Human-readable status label matching iOS `NeedsYouItem.kindLine`. */
    val kindLine: String
        get() {
            if (asked != null && asked.goingAhead) {
                asked.stateText?.let { return it }
            }
            return when (kind) {
                NeedsYouKind.APPROVAL -> tr("Approval needed")
                NeedsYouKind.QUESTION -> if (questions > 1) trf("%s questions", questions) else tr("Question")
                NeedsYouKind.WORKSTREAM -> NeedsYouWorkWait.labelFor(workWait)
            }
        }

    companion object {
        const val CAPABILITY = NotifierPluginCapabilities.CAPABILITY_WAITING_LIST
        const val PATH = "/api/plugins/conduit_push/waiting"
        const val DISTANT_PAST = -62_135_769_600.0

        /**
         * Parses one row of `waiting[]` from `GET /api/plugins/conduit_push/waiting`
         * (iOS `NeedsYouItem.init?(host:profile:)`). Returns null when malformed or naming no chat.
         */
        fun parseWaitingRow(element: JsonElement?, profile: String): NeedsYouItem? {
            val host = element as? JsonObject ?: return null
            val waitId = host.str("id")?.takeIf { it.isNotEmpty() } ?: return null
            val kind = NeedsYouKind.fromWire(host.str("kind")) ?: return null
            val work = host.str("work")?.trim()?.takeIf { it.isNotEmpty() }
            val workWait = NeedsYouWorkWait.fromWire(host.str("reason"))
            // A reason this Conduit doesn't know yet still lists the row as "Needs you",
            // but a workstream row without a work ref is dropped (iOS NeedsYou.swift:122).
            if (kind == NeedsYouKind.WORKSTREAM && work == null) return null
            val ids = parseSessionIds(host["session_ids"])
            if (ids.isEmpty()) return null
            val at = (host["at"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }
            return NeedsYouItem(
                waitId = waitId,
                profile = profile,
                kind = kind,
                sessionIds = ids,
                title = host.str("title")?.trim().orEmpty(),
                summary = host.str("summary")?.trim().orEmpty(),
                questions = (host["questions"] as? JsonPrimitive)?.intOrNull ?: 0,
                since = at ?: DISTANT_PAST,
                roomId = host.str("room")?.trim()?.takeIf { it.isNotEmpty() },
                work = work,
                workWait = if (kind == NeedsYouKind.WORKSTREAM) workWait else null,
            )
        }

        /**
         * Parses one row of `questions[]` from `GET /api/plugins/conduit_push/waiting`
         * (open `work_propose` or timed-out `clarify` kept past its turn; iOS `NeedsYouItem.init?(question:profile:)`).
         * Returns null when not an open answerable proposal or when it names no session id.
         */
        fun parseQuestionRow(element: JsonElement?, profile: String): NeedsYouItem? {
            val row = element as? JsonObject ?: return null
            val asked = BotWorkCoordination.CoordinationItem.parse(row) ?: return null
            if (asked.kind != BotWorkCoordination.Kind.PROPOSAL) return null
            if (!(asked.canAnswer || (asked.answersInWords && asked.status == "open"))) return null
            val ids = parseSessionIds(row["session_ids"])
            if (ids.isEmpty()) return null
            return NeedsYouItem(
                waitId = "asked-${asked.id}",
                profile = profile,
                kind = NeedsYouKind.QUESTION,
                sessionIds = ids,
                title = row.str("chat_title")?.trim().orEmpty(),
                summary = asked.text.trim(),
                questions = 1,
                since = asked.at,
                asked = asked,
            )
        }

        /**
         * Parses a full `GET /api/plugins/conduit_push/waiting` response into [NeedsYouItem] rows
         * (`waiting[]` + open `questions[]`), attaching the resolved relay gateway id (iOS
         * `NeedsYouItem.items(listed:profile:installationID:)`).
         *
         * Returns null when the response does not contain a `waiting` array (e.g. error body).
         */
        fun parseList(
            response: JsonObject,
            profile: String,
            installationId: String? = null,
        ): List<NeedsYouItem>? {
            val listed = response["waiting"] as? JsonArray ?: return null
            val gateways = response["gateways"] as? JsonObject
            val ownGateway = installationId
                ?.lowercase()
                ?.let { gateways?.str(it) }
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            val fallbackGateway = response.str("gateway_id")?.trim()?.takeIf { it.isNotEmpty() }
            val gatewayId = ownGateway ?: fallbackGateway

            val waits = listed.mapNotNull { row ->
                parseWaitingRow(row, profile)?.copy(relayGatewayId = gatewayId)
            }
            val asked = (response["questions"] as? JsonArray).orEmpty().mapNotNull { row ->
                parseQuestionRow(row, profile)?.copy(relayGatewayId = gatewayId)
            }
            return waits + asked
        }

        /** Whether two items represent the same wait regardless of profile casing. */
        fun sameWait(a: NeedsYouItem, b: NeedsYouItem): Boolean =
            a.waitId == b.waitId && a.profile.equals(b.profile, ignoreCase = true)

        /**
         * Whether two dashboards list one wait of one Hermes. Its id and profile aren't enough: every Hermes numbers
         * its questions from P1. The chat it is in tells them apart, as iOS' `combinedHermesGroups` does. A copy of
         * a Hermes has the same chats, but pairs with this phone under its own gateway.
         */
        fun sameWaitAndChat(a: NeedsYouItem, b: NeedsYouItem): Boolean =
            sameWait(a, b) && a.sessionIds.any { it in b.sessionIds } &&
                (a.relayGatewayId == null || b.relayGatewayId == null || a.relayGatewayId == b.relayGatewayId)

        private fun parseSessionIds(element: JsonElement?): List<String> =
            (element as? JsonArray).orEmpty().mapNotNull { el ->
                (el as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
            }

        private fun JsonObject.str(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}

/**
 * Wire client for `GET /api/plugins/conduit_push/waiting` returning parsed [NeedsYouItem] rows.
 * Note: matches iOS `AppState+NeedsYou.swift` which uses standard `?profile=` (omitted for `"default"`).
 */
class NeedsYouApi(
    private val request: DashboardRequest,
    private val installationId: () -> String? = { null },
) {
    suspend fun fetchWaiting(profile: String): List<NeedsYouItem>? {
        val response = request.request("GET", NeedsYouItem.PATH, profile, emptyList(), null)
        return NeedsYouItem.parseList(response, profile = profile, installationId = installationId())
    }
}

/**
 * Reactive store holding every profile's [NeedsYouItem] rows (newest first), with optimistic
 * suppression of answered waits matching iOS `NeedsYouStore` (`Conduit/Services/NeedsYou.swift`).
 */
class NeedsYouStore(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class AnsweredWait(
        val waitId: String,
        val profile: String,
        val atMs: Long,
        val dashboardId: String?,
    )

    private val lock = Any()
    private val _items = MutableStateFlow<List<NeedsYouItem>>(emptyList())
    val items: StateFlow<List<NeedsYouItem>> = _items.asStateFlow()

    private var dashboardId: String? = null
    private val answeredWaits = ArrayList<AnsweredWait>()

    /** Currently active dashboard scope held by this store. */
    fun currentDashboardId(): String? = synchronized(lock) { dashboardId }

    fun count(profile: String): Int =
        _items.value.count { it.profile.equals(profile, ignoreCase = true) }

    fun apply(
        read: List<NeedsYouItem>,
        profile: String,
        dashboardId: String? = currentDashboardId(),
    ) {
        synchronized(lock) {
            if (dashboardId != this.dashboardId) {
                resetLocked(dashboardId)
            }
            val now = clockMs()
            pruneAnsweredLocked(now)
            val filtered = read.filterNot { isAnsweredLatelyLocked(it, dashboardId, now) }
            val merged = (_items.value.filterNot { it.profile.equals(profile, ignoreCase = true) } + filtered)
                .sortedByDescending { it.since }
            if (merged != _items.value) {
                _items.value = merged
            }
        }
    }

    /**
     * Immediately removes an answered coordination question and suppresses it for
     * [ANSWERED_HOLD_MS] so an in-flight `/waiting` read cannot resurrect it.
     */
    fun dropAnsweredQuestion(
        questionId: String,
        profile: String,
        dashboardId: String? = null,
    ) {
        synchronized(lock) {
            val effectiveDashboardId = dashboardId ?: this.dashboardId
            if (effectiveDashboardId != this.dashboardId) return
            val waitId = "asked-$questionId"
            val now = clockMs()
            pruneAnsweredLocked(now)
            answeredWaits += AnsweredWait(waitId, profile, now, effectiveDashboardId)
            val kept = _items.value.filterNot {
                it.waitId == waitId && it.profile.equals(profile, ignoreCase = true)
            }
            if (kept != _items.value) {
                _items.value = kept
            }
        }
    }

    /**
     * Immediately removes the approvals waiting in a chat known by any of [sessionIds], once one was answered or
     * withdrawn, and suppresses those waits as [dropAnsweredQuestion] does. The plugin gives each wait its own id,
     * so the chat's next approval still shows. A drop for another [dashboardId] than the store's now is ignored,
     * as it is for a question.
     */
    fun dropApproval(sessionIds: Collection<String>, profile: String?, dashboardId: String? = null) {
        synchronized(lock) {
            if (dashboardId != null && dashboardId != this.dashboardId) return
            val scope = this.dashboardId
            val (ended, kept) = _items.value.partition { item ->
                item.kind == NeedsYouKind.APPROVAL &&
                    (profile == null || item.profile.equals(profile, ignoreCase = true)) &&
                    item.sessionIds.any { it in sessionIds }
            }
            if (ended.isEmpty()) return
            val now = clockMs()
            pruneAnsweredLocked(now)
            ended.forEach { answeredWaits += AnsweredWait(it.waitId, it.profile, now, scope) }
            _items.value = kept
        }
    }

    fun forgetProfilesOtherThan(profiles: Set<String>) {
        synchronized(lock) {
            val kept = _items.value.filter { item ->
                profiles.any { it.equals(item.profile, ignoreCase = true) }
            }
            if (kept != _items.value) {
                _items.value = kept
            }
        }
    }

    fun reset(dashboardId: String? = null) {
        synchronized(lock) {
            resetLocked(dashboardId)
        }
    }

    private fun resetLocked(dashboardId: String?) {
        this.dashboardId = dashboardId
        answeredWaits.clear()
        if (_items.value.isNotEmpty()) {
            _items.value = emptyList()
        }
    }

    private fun pruneAnsweredLocked(nowMs: Long) {
        answeredWaits.removeAll { nowMs - it.atMs >= ANSWERED_HOLD_MS }
    }

    private fun isAnsweredLatelyLocked(item: NeedsYouItem, dashboardId: String?, nowMs: Long): Boolean =
        answeredWaits.any {
            it.waitId == item.waitId &&
                it.profile.equals(item.profile, ignoreCase = true) &&
                it.dashboardId == dashboardId &&
                nowMs - it.atMs < ANSWERED_HOLD_MS
        }

    companion object {
        const val ANSWERED_HOLD_MS = 30_000L
    }
}
