package app.conduit.android.push

import app.conduit.android.data.tr
import app.conduit.android.proto.Approval
import app.conduit.android.proto.Parse
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.security.MessageDigest

/**
 * Approve, Reject and Reply on Conduit notifications, the Android port of iOS
 * `Shared/Notifications/ApprovalNotifications.swift` and
 * `Shared/Notifications/ChatReplyNotifications.swift`.
 *
 * An approval push's buttons answer through the host's plugin
 * (`POST /waiting/approval`). Approve needs the command shown first, so only a
 * verified push, with Full previews on, whose `decision.command` is the one
 * `decision.command_sha` names, offers Approve; every other answerable
 * approval gets Reject and Review. A finished reply's push offers Reply, whose
 * words go to its chat as typed.
 *
 * Pure Kotlin/JSON: no Android classes, so the rules can be tested on the JVM.
 */
object NotificationActions {

    /** Approve, Reject and Review: the push showed the command. */
    const val approvalCategory = "HERMES_APPROVAL"

    /** Reject and Review: no command shown (no encryption, `redact on`, below Full previews, or too long). */
    const val rejectOnlyCategory = "HERMES_APPROVAL_REJECT"

    /** A finished reply's category: Reply takes text and opens its chat. */
    const val replyCategory = "CHAT_REPLY"

    /** A Pulse push's category: Quiet for today pauses Pulse notifications. */
    const val pulseCategory = "PULSE"

    /** Button labels, verbatim from iOS (`NotificationCategories.swift`). */
    val approveTitle: String get() = tr("Approve")
    val rejectTitle: String get() = tr("Reject")
    val reviewTitle: String get() = tr("Review")
    val replyTitle: String get() = tr("Reply")
    val replyPlaceholder: String get() = tr("Message")
    val quietTodayTitle: String get() = tr("Quiet for today")

    /** The host's route, profile-scoped. */
    const val answerPath = "/api/plugins/conduit_push/waiting/approval"

    /** Peer-hosted room approval answer route (root-scoped). */
    const val roomApprovalAnswerPath = "/api/plugins/conduit_push/rooms/approvals/answer"

    /** Pulse settings route (root-scoped), used by Quiet for today. */
    const val pulsePath = "/api/plugins/conduit_push/pulse"

    /** The notification Conduit posts when an answer didn't go: one per chat. */
    const val notSentIdentifierPrefix = "approval-not-sent-"

    /** The notification Conduit posts when Quiet for today couldn't reach Hermes. */
    const val pulseQuietRetryId = 42198

    /** Sentinel session ID for taps that open a top-level surface (Pulse, Room Invites, Feed reports) instead of a chat. */
    const val SURFACE_SESSION_ID = "__surface__"

    /** The longest command a push carries (notifier MAX_PUSH_COMMAND_CHARS). */
    const val maxCommandCharacters = 600

    /** The command an approval's decision carries for Approve, and the sha256 that names it. */
    data class ShownCommand(val command: String, val sha: String)

    /**
     * The command an approval's decision carries for Approve, when it is the
     * one its sha256 names; null for any other push.
     */
    fun shownCommand(decision: JsonObject?): ShownCommand? {
        val command = decision?.raw("command") ?: return null
        if (command.isBlank()) return null
        if (command.codePointCount(0, command.length) > maxCommandCharacters) return null
        val sha = decision.raw("command_sha")?.lowercase() ?: return null
        if (sha != commandSHA(command)) return null
        return ShownCommand(command, sha)
    }

    /** Whether the push's plugin takes an answer from its notification. */
    fun takesAnswers(decision: JsonObject?): Boolean {
        if (decision?.raw("kind") != "approval") return false
        return (decision["push_answers"] as? JsonPrimitive)?.booleanOrNull == true
    }

    /**
     * The category an approval push gets: Approve too only when it's sealed
     * (`verified`), carries the command and Full previews shows it. Null for
     * any other push, and for a plugin that takes no answer from it.
     */
    fun category(type: String?, decision: JsonObject?, verified: Boolean, showsPreviews: Boolean): String? {
        if (type != "approval.needed" || !takesAnswers(decision)) return null
        if (verified && showsPreviews && shownCommand(decision) != null) return approvalCategory
        return rejectOnlyCategory
    }

    /**
     * The category a Direct Connection approval alert gets: Approve too only
     * when Full previews shows the command (<= [maxCommandCharacters]); every
     * other answerable Direct approval gets Reject and Review.
     */
    fun directApprovalCategory(command: String?, showsPreviews: Boolean): String {
        val clean = command?.trim().orEmpty()
        if (showsPreviews && clean.isNotEmpty() && clean.codePointCount(0, clean.length) <= maxCommandCharacters) {
            return approvalCategory
        }
        return rejectOnlyCategory
    }

    /** Whether [type] is a Pulse notification (`pulse.<kind>`). */
    fun isPulseType(type: String?): Boolean = type?.startsWith("pulse.") == true

    /** The notification's text with the command Approve runs under it (without duplicating if identical). */
    fun body(description: String, command: String): String {
        val shown = description.trim()
        val trimmedCommand = command.trim()
        return if (shown.isEmpty() || shown == trimmedCommand) command else "$shown\n\n$command"
    }

    /** The sha256 of [command] as lowercase hex, as the notifier writes it. */
    fun commandSHA(command: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(command.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * Whether a push offers Reply: a chat's reply (`response.ready`) that
     * names its chat, outside a group room (a room's words go to every agent
     * in it, which a one-line reply from the Lock Screen shouldn't). The room
     * comes from `room.id`, as iOS `ReadChatHint.note`/`roomThread` read it.
     */
    fun offersReply(type: String?, sessionId: String?, roomId: String?): Boolean {
        if (type != "response.ready") return false
        val session = sessionId?.trim().orEmpty()
        val room = roomId?.trim().orEmpty()
        return session.isNotEmpty() && room.isEmpty()
    }

    /** The words a Reply sent, trimmed; null when there are none. */
    fun replyText(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        return text.takeIf { it.isNotEmpty() }
    }

    /** The group room a push opens, from `room.id` in its routing; null for a chat's own push. */
    fun roomId(routing: JsonObject?): String? = (routing?.get("room") as? JsonObject)?.text("id")

    /**
     * The chat a tap on this push opens, from its authenticated routing
     * (verified, or a keyless pairing's plaintext): the same choice
     * [PushNotifier] makes for a tap. Null for a push that doesn't verify.
     */
    fun pushTap(
        payload: JsonObject,
        records: List<NotificationE2E.KeyRecord>,
        knownGatewayIds: Set<String>,
        keysProvisioned: Boolean,
        now: Long = System.currentTimeMillis(),
    ): PushTap? {
        val routing = try {
            when (val evaluation = NotificationE2E.evaluate(
                userInfo = payload,
                records = records,
                knownGatewayIds = knownGatewayIds,
                keysProvisioned = keysProvisioned,
                now = now,
            )) {
                is NotificationE2E.Evaluation.Verified -> evaluation.routingPayload()
                is NotificationE2E.Evaluation.Legacy -> NotificationE2E.plaintextRouting(payload)
                is NotificationE2E.Evaluation.Untrusted -> return null
            }
        } catch (t: Throwable) {
            return null
        }
        return routingTap(routing)
    }

    /**
     * The tap one authenticated routing payload names: its chat (the stored
     * id when it carries one, else the session id, else the first listed
     * session id), the alternates derived only from its `session_ids`, the
     * workstream ref it carries (`work`, a bot workstream's chat) and its
     * structured decision, so a tap can draw the approval inline when no id
     * resumes (#145). Null when it names no chat.
     */
    fun routingTap(routing: JsonObject): PushTap? {
        val routingSessionIds = (routing["session_ids"] as? JsonArray).orEmpty()
            .mapNotNull {
                (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull?.trim()?.takeIf { id -> id.isNotEmpty() }
            }
        val roomObj = routing["room"] as? JsonObject
        val roomId = roomObj?.text("id") ?: routing.text("room")
        val type = routing.text("type")
        val workRef = routing.text("work")
        val chatSession = routing.text("stored_session_id")
            ?: routing.text("session_id")
            ?: routingSessionIds.firstOrNull()
        val chat = when {
            type == "room.invite" || isPulseType(type) || type == "feed.report" || type == "phone.changes" ->
                chatSession ?: SURFACE_SESSION_ID
            chatSession != null -> chatSession
            workRef != null -> SURFACE_SESSION_ID
            roomId != null -> SURFACE_SESSION_ID
            else -> return null
        }
        val decision = routing["decision"] as? JsonObject
        return PushTap(
            sessionId = chat,
            profile = routing.text("profile"),
            type = type,
            durableSessionId = routing.text("stored_session_id") ?: routing.text("session_key"),
            hasDecision = decision != null,
            hasCall = routing["call"] is JsonObject,
            alternateSessionIds = TapChat.sanitizeAlternates(chat, routingSessionIds),
            workRef = workRef,
            roomId = roomId,
            decision = decision,
            command = decision?.raw("command")?.takeIf { it.isNotBlank() } ?: routing.raw("command")?.takeIf { it.isNotBlank() },
            description = if (type == "feed.report") null
            else decision?.text("description") ?: routing.text("summary") ?: routing.text("description"),
            feedReport = (routing["feed"] as? JsonObject)?.takeIf { type == "feed.report" }?.let {
                FeedReportTap.of(it.text("id"), it.text("report"), routing.text("dashboard_id"))
            },
        )
    }

    /**
     * The approval a tap can draw and answer inline when its chat cannot be
     * resumed (#145): built from the push's structured decision, or from a
     * plain command the row carried, keyed on the decision's `session_key`
     * (the id `POST /waiting/approval` takes) and answered through that
     * route. Null when the tap carries neither — nothing was shown to
     * approve, so nothing is offered.
     *
     * @param fallbackSessionId the id the tap opens, used when the decision
     * names no session of its own.
     */
    fun waitingApproval(tap: PushTap, fallbackSessionId: String): Approval? {
        val decision = tap.decision
        val command = decision?.raw("command")?.takeIf { it.isNotBlank() }
            ?: tap.command?.takeIf { it.isNotBlank() }
        if (decision == null && command == null) return null
        val sessionId = decision?.text("session_key")?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackSessionId.trim().takeIf { it.isNotEmpty() }
            ?: return null
        val base = decision?.let { Parse.approval(it, sessionId) }
            ?: Approval(
                sessionId = sessionId,
                requestId = "",
                command = command.orEmpty(),
                description = tap.description,
            )
        val sha = decision?.text("command_sha")?.trim()?.takeIf { it.isNotEmpty() } ?: command?.let { commandSHA(it) }
        return base.copy(
            command = base.command.ifBlank { command.orEmpty() },
            commandSha = sha,
            answerViaWaitingPost = true,
            // That route takes no wider answer, and approves only the command that was shown.
            choices = if (command != null && sha != null) listOf("once", "deny") else listOf("deny"),
        )
    }

    /**
     * What an approval notification's Approve or Reject answers: the push's
     * chat, profile, dashboard and relay gateway, and the command it showed.
     * Approve only on a push that verifies and carries the command (as the
     * notifier decided when it gave it the button); Reject on any approval
     * push whose plugin takes it, a keyless pairing's too. Each sealed push
     * answers once, by its replay key in `seen`. Null for anything else, which
     * the buttons never act on.
     */
    fun approvalAnswerTarget(
        payload: JsonObject,
        approve: Boolean,
        records: List<NotificationE2E.KeyRecord>,
        knownGatewayIds: Set<String>,
        keysProvisioned: Boolean,
        seen: SeenStore,
        now: Long = System.currentTimeMillis(),
    ): ApprovalAnswerTarget? {
        val evaluation = try {
            NotificationE2E.evaluate(
                userInfo = payload,
                records = records,
                knownGatewayIds = knownGatewayIds,
                keysProvisioned = keysProvisioned,
                now = now,
            )
        } catch (t: Throwable) {
            return null
        }
        val routing: JsonObject
        val replayKey: String?
        when (evaluation) {
            is NotificationE2E.Evaluation.Verified -> {
                if (evaluation.type != "approval.needed") return null
                routing = evaluation.routingPayload()
                replayKey = evaluation.envelope.replayKey
            }
            is NotificationE2E.Evaluation.Legacy -> {
                routing = NotificationE2E.plaintextRouting(payload)
                if (routing.text("type") != "approval.needed" || approve) return null
                replayKey = null
            }
            is NotificationE2E.Evaluation.Untrusted -> return null
        }
        val decision = routing["decision"] as? JsonObject
        if (!takesAnswers(decision)) return null
        val session = decision?.text("session_key") ?: return null
        // A plaintext push never showed a command, so it has none to name.
        val shown = replayKey?.let { shownCommand(decision) }
        if (approve && shown == null) return null
        if (replayKey != null && !seen.insert(replayKey, "answered", now)) return null
        return ApprovalAnswerTarget(
            dashboardId = routing.text("dashboard_id"),
            gatewayId = routing.text("gateway_id"),
            profile = routing.text("profile"),
            sessionId = session,
            commandSha = shown?.sha,
        )
    }

    /** The notification saying an answer from a notification didn't go, and why. */
    data class NotSent(val title: String, val body: String)

    /** [NotSent] for [outcome], or null when the answer went. */
    fun notSent(outcome: ApprovalAnswerOutcome, approve: Boolean): NotSent? {
        if (outcome == ApprovalAnswerOutcome.Answered) return null
        val title = if (approve) tr("Not approved") else tr("Not rejected")
        val body = when (outcome) {
            ApprovalAnswerOutcome.NotWaiting ->
                tr("Hermes wasn't waiting on it any more. Tap to open the chat.")
            ApprovalAnswerOutcome.Changed ->
                tr("Hermes is waiting on another command now. Tap to review it.")
            ApprovalAnswerOutcome.Unavailable ->
                tr("Conduit couldn't answer it from the notification. Tap to answer it in the chat.")
            ApprovalAnswerOutcome.Failed, ApprovalAnswerOutcome.Answered ->
                tr("Conduit couldn't reach Hermes in time. Tap to answer it in the chat.")
        }
        return NotSent(title, body)
    }

    /** One per chat: a second failure there replaces the first (iOS `notSentIdentifier`). */
    fun notSentId(sessionId: String?): Int =
        (notSentIdentifierPrefix + commandSHA(sessionId.orEmpty()).take(16)).hashCode() and 0x7fffffff

    private fun JsonObject.text(key: String): String? =
        raw(key)?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.raw(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull
}

/**
 * What an approval notification's Approve or Reject answers: the chat and
 * profile it came from, on which dashboard and relay gateway, and the command
 * it showed (nil for Reject on one that showed none).
 */
data class ApprovalAnswerTarget(
    val dashboardId: String?,
    val gatewayId: String?,
    val profile: String?,
    val sessionId: String,
    val commandSha: String?,
) {
    /** The route's body for approve (once) or reject (deny). */
    fun body(approve: Boolean): JsonObject = buildJsonObject {
        put("session_id", sessionId)
        put("choice", if (approve) "once" else "deny")
        commandSha?.let { put("command_sha", it) }
    }
}

/** How an answer from a notification went, from the host's answer. */
enum class ApprovalAnswerOutcome {
    /** Hermes took it. */
    Answered,

    /** Hermes no longer waits on it (answered elsewhere, timed out, the turn moved on). */
    NotWaiting,

    /** Hermes waits on another command in that chat now. */
    Changed,

    /** The host couldn't be reached, didn't take it in time, or refused it. */
    Failed,

    /**
     * It never left the phone: the push no longer verifies or was answered
     * already, its dashboard is gone from this phone, or Approve was pressed
     * while the phone was locked.
     */
    Unavailable;

    companion object {
        /** `POST /waiting/approval`'s answer. */
        fun from(response: JsonObject): ApprovalAnswerOutcome =
            when ((response["status"] as? JsonPrimitive)?.contentOrNull) {
                "answered" -> Answered
                "not_waiting", "too_late" -> NotWaiting
                "changed" -> Changed
                else -> Failed
            }
    }
}
