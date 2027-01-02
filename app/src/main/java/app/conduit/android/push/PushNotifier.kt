package app.conduit.android.push

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.graphics.drawable.IconCompat
import app.conduit.android.data.Feed
import app.conduit.android.data.FeedReport
import app.conduit.android.data.tr
import app.conduit.android.proto.BotMode
import app.conduit.android.ui.HeldSends
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** Where a tap on a Conduit notification takes the app. */
data class PushTap(
    /** The chat to open: its stored id when the push names one (or [NotificationActions.SURFACE_SESSION_ID] for surface taps). */
    val sessionId: String,
    val profile: String?,
    /** A Reply's words to send once that chat opens (iOS issue 3607); null for a plain tap. */
    val reply: String? = null,
    /** The push's type (`response.ready`, `pulse.*`, `room.invite`, `feed.report`, etc.), when routing carried one. */
    val type: String? = null,
    /** The durable conversation id the payload explicitly carried (`stored_session_id`/`session_key`). */
    val durableSessionId: String? = null,
    /** The push carried a structured decision to answer. */
    val hasDecision: Boolean = false,
    /** The push carried a call request. */
    val hasCall: Boolean = false,
    /** Other ids the same chat goes by, tried in order when [sessionId] can't be resumed (issue #145). */
    val alternateSessionIds: List<String> = emptyList(),
    /** The workstream this wait is in (the row's `work` ref); null for ordinary chats (#145). */
    val workRef: String? = null,
    /** The group room the push is about; a tap opens this room, not the member chat it also names. */
    val roomId: String? = null,
    /** The structured decision the push carried, when it carried one (the approval a dead-end resume draws inline). */
    val decision: JsonObject? = null,
    /** The raw command an approval push/row carried, when it carried one. */
    val command: String? = null,
    /** An approval's description (Hermes' words) as the push/row carried it. */
    val description: String? = null,
    /** The Inbox feed report a `feed.report` push is about. */
    val feedReport: FeedReportTap? = null,
) {
    /**
     * Whether this tap could be a Pulse reply push (iOS `opensPulseScreen`,
     * PulseFeed.swift): a plain reply tap — no Reply words, no decision, no
     * call. The caller still checks the tap's chat is Pulse's home chat.
     */
    val mightOpenPulseScreen: Boolean
        get() = type == "response.ready" && reply == null && !hasDecision && !hasCall

    /** Whether this tap is a reply from Pulse's own chat, which opens the Pulse screen where it is a card. */
    fun isPulseHomeReply(homeChatId: String?, homeProfile: String?): Boolean {
        if (!mightOpenPulseScreen) return false
        val home = homeChatId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (sessionId != home && durableSessionId != home) return false
        val tapProfile = profile?.trim()?.takeIf { it.isNotEmpty() } ?: return true
        val homeName = homeProfile?.trim()?.takeIf { it.isNotEmpty() } ?: "default"
        return tapProfile.equals(homeName, ignoreCase = true)
    }
}

/** The report a `feed.report` tap opens. It names ids only; the report itself is read when it opens. */
data class FeedReportTap(val feedId: String, val reportId: String, val dashboardId: String?) {
    companion object {
        /** Null unless both ids look like the notifier's own. */
        fun of(feedId: String?, reportId: String?, dashboardId: String?): FeedReportTap? =
            if (Feed.isId(feedId) && FeedReport.isId(reportId)) {
                FeedReportTap(feedId!!, reportId!!, dashboardId?.trim()?.ifEmpty { null })
            } else {
                null
            }
    }
}

/** Collects every non-sentinel session ID carried by a [PushTap] plus [extra] IDs. */
internal fun PushTap?.sessionIds(vararg extra: String?): List<String> = (
    extra.filterNotNull() + listOfNotNull(
        this?.sessionId?.takeIf { it != NotificationActions.SURFACE_SESSION_ID },
        this?.durableSessionId,
    ) + this?.alternateSessionIds.orEmpty()
    ).cleanSet().toList()

/** The tap a launched or foregrounded MainActivity handed over, until AppNav routes it. */
object PushTapBus {
    private val _pending = MutableStateFlow<PushTap?>(null)
    val pending: StateFlow<PushTap?> = _pending.asStateFlow()

    fun set(tap: PushTap) {
        _pending.value = tap
    }

    fun consume() {
        _pending.value = null
    }
}

/**
 * A Reply's words held for the chat they belong to, until that chat's screen
 * takes them exactly once. [PushTapBus.consume] may clear the tap before the
 * chat composes, so the words are copied here by AppNav first (iOS hands them
 * to the chat its route opens, issue 3607).
 */
object ChatReplyHandoff {
    private val lock = Any()

    /** A chat by its saved dashboard and its stored id there. */
    data class Chat(val dashboardId: String?, val sessionId: String)

    private val _pending = MutableStateFlow<Map<Chat, String>>(emptyMap())

    /** The words still waiting, by chat. */
    val pending: StateFlow<Map<Chat, String>> = _pending.asStateFlow()

    fun put(dashboardId: String?, sessionId: String, text: String) {
        if (sessionId.isBlank() || text.isBlank()) return
        synchronized(lock) { _pending.value = _pending.value + (Chat(dashboardId, sessionId) to text) }
    }

    /** Takes the words held for [sessionId] on [dashboardId], or null when there are none. */
    fun take(dashboardId: String?, sessionId: String): String? = synchronized(lock) {
        val chat = Chat(dashboardId, sessionId)
        val text = _pending.value[chat] ?: return null
        _pending.value = _pending.value - chat
        text
    }
}

/** What opening a push's chat still needs beyond its alternate ids (#145). */
data class WaitingChatOpen(
    /** The approval to draw inline if no id resumes (or on top of a Bot Chat that did). */
    val approval: app.conduit.android.proto.Approval? = null,
    /** Whether the tap was an approval tap, so an exhausted resume chain explains itself as one. */
    val approvalTap: Boolean = false,
)

/**
 * A push tap's inline approval, held for the chat its route opens until that
 * chat's ViewModel takes it exactly once (AppNav puts it before navigating,
 * as it does a Reply's words, #145). Bounded like [ChatAlternateIds].
 */
object WaitingApprovalHandoff {
    private const val MAX_ENTRIES = 16
    private val lock = Any()
    private val pending = LinkedHashMap<String, WaitingChatOpen>()

    fun put(sessionId: String, open: WaitingChatOpen) {
        val key = sessionId.trim()
        if (key.isEmpty()) return
        synchronized(lock) {
            pending.remove(key)
            pending[key] = open
            while (pending.size > MAX_ENTRIES) {
                val oldest = pending.entries.iterator().next().key
                pending.remove(oldest)
            }
        }
    }

    /** Takes what [sessionId] still needs, or null when its open named nothing more. */
    fun take(sessionId: String): WaitingChatOpen? = synchronized(lock) { pending.remove(sessionId.trim()) }

    /** Clears held approvals (tests). */
    internal fun clear() = synchronized(lock) { pending.clear() }
}

/** A chat or group room the user just opened, or with [includeWaiting] removed. */
data class OpenedChat(
    val profile: String?,
    val sessionIds: Collection<String> = emptyList(),
    val workRef: String? = null,
    val roomId: String? = null,
    val includeWaiting: Boolean = false,
    /** A group invite was answered without opening the room, so only the invite counts as seen. */
    val invitesOnly: Boolean = false,
)

/**
 * The chat, beside workstream, or group room currently on screen, so pushes
 * about what the user is already looking at never interrupt them (iOS keeps
 * every remote push quiet while Conduit is in front, `ConduitApp.swift:294-380`).
 */
object VisibleChat {
    private data class Shown(
        val sessionIds: Set<String>,
        val profile: String?,
        val workRef: String? = null,
        val dashboardId: String? = null,
        val owner: Any? = null,
    )

    private data class RoomShown(val roomId: String, val dashboardId: String? = null)

    @Volatile
    private var shown: Shown? = null

    /** A full-screen overlay chat (the assistant) above [shown]; it shadows [shown] until cleared. */
    @Volatile
    private var overlay: Shown? = null

    @Volatile
    private var beside: Shown? = null

    @Volatile
    private var visibleRoom: RoomShown? = null

    private data class Away(val owner: Any, val chat: () -> Shown?)

    /** The assistant's chat behind the other apps. It isn't on screen, so only [isToldAway] looks at it. */
    @Volatile
    private var away: Away? = null

    fun show(
        live: String?,
        stored: String?,
        profile: String?,
        extraSessionIds: Collection<String> = emptyList(),
        workRef: String? = null,
        dashboardId: String? = null,
        owner: Any? = null,
    ) {
        shown = buildShown(listOfNotNull(live, stored) + extraSessionIds, profile, workRef, dashboardId, owner)
    }

    fun clear(owner: Any? = null) {
        if (owner == null || shown?.owner === owner) shown = null
    }

    /** Whether [sessionId] is the chat of the chat screen, not one over or beside it. */
    fun isMainChat(sessionId: String): Boolean = shown?.sessionIds?.contains(sessionId) == true

    fun showOverlay(
        live: String?,
        stored: String?,
        profile: String?,
        extraSessionIds: Collection<String> = emptyList(),
        workRef: String? = null,
        dashboardId: String? = null,
        owner: Any? = null,
    ) {
        val next = buildShown(listOfNotNull(live, stored) + extraSessionIds, profile, workRef, dashboardId, owner)
        if (next != null) overlay = next else if (overlay?.owner === owner) overlay = null
    }

    fun clearOverlay(owner: Any? = null) {
        if (owner == null || overlay?.owner === owner) overlay = null
    }

    fun showBeside(
        live: String?,
        stored: String?,
        profile: String?,
        extraSessionIds: Collection<String> = emptyList(),
        workRef: String? = null,
        dashboardId: String? = null,
        owner: Any? = null,
    ) {
        beside = buildShown(listOfNotNull(live, stored) + extraSessionIds, profile, workRef, dashboardId, owner)
    }

    fun clearBeside(owner: Any? = null) {
        if (owner == null || beside?.owner === owner) beside = null
    }

    /** The chat [owner] keeps behind the other apps. [sessionIds] gives none while the person wouldn't notice its news there. */
    fun keepAway(owner: Any, profile: () -> String?, dashboardId: () -> String?, sessionIds: () -> Collection<String>) {
        away = Away(owner) { buildShown(sessionIds(), profile(), null, dashboardId(), owner) }
    }

    fun clearAway(owner: Any? = null) {
        if (owner == null || away?.owner === owner) away = null
    }

    /** Whether the bubble or the voice already tells the person about this chat. Neither can answer what [isWaiting]. */
    fun isToldAway(sessionIds: Collection<String>, profile: String?, dashboardId: String?, isWaiting: Boolean): Boolean =
        !isWaiting && matchesSurface(away?.chat?.invoke(), sessionIds.cleanSet(), profile.clean(), null, dashboardId.clean())

    fun showRoom(roomId: String?, dashboardId: String? = null) {
        visibleRoom = roomId.clean()?.let { RoomShown(it, dashboardId.clean()) }
    }

    fun clearRoom(roomId: String? = null) {
        val target = roomId.clean()
        if (target == null || visibleRoom?.roomId.equals(target, ignoreCase = true)) {
            visibleRoom = null
        }
    }

    /** Whether a push about this chat, workstream, or room is already on screen. */
    fun matches(
        sessionId: String?,
        storedSessionId: String?,
        profile: String?,
        alternateSessionIds: List<String> = emptyList(),
        workRef: String? = null,
        roomId: String? = null,
        dashboardId: String? = null,
        isWaiting: Boolean = false,
    ): Boolean {
        val cleanDash = dashboardId.clean()
        val cleanRoom = roomId.clean()
        if (cleanRoom != null) {
            val onRoom = visibleRoom ?: return false
            return cleanRoom.equals(onRoom.roomId, ignoreCase = true) && matchesDashboard(cleanDash, onRoom.dashboardId)
        }
        val incomingIds = (listOfNotNull(sessionId, storedSessionId) + alternateSessionIds).cleanSet()
        val cleanProfile = profile.clean()
        val cleanWork = workRef.clean()
        val primary = overlay ?: shown
        // Overlay cannot answer approvals or input prompts, so only suppress non-waiting alerts.
        val primaryMatches = if (overlay != null && isWaiting) {
            false
        } else {
            matchesSurface(primary, incomingIds, cleanProfile, cleanWork, cleanDash)
        }
        return primaryMatches ||
            (overlay == null && !isWaiting && matchesSurface(beside, incomingIds, cleanProfile, cleanWork, cleanDash))
    }

    /**
     * Whether opening [opened] settles [alert]: the rules of [matches], with it as the one shown. An approval or
     * question is settled only by the screen that can answer it, not by the overlay, a pane beside or a work row.
     */
    fun settles(opened: OpenedChat, alert: DirectAlert): Boolean {
        if (opened.invitesOnly && alert.type != "room.invite") return false
        val room = (alert.roomId ?: (alert.room?.get("id") as? JsonPrimitive)?.contentOrNull).clean()
        val sessionKey = (alert.decision?.get("session_key") as? JsonPrimitive)?.contentOrNull
        val ids = (listOfNotNull(alert.sessionId, alert.durableSessionId, sessionKey) + alert.sessionIds).cleanSet()
        if (!opened.includeWaiting && alert.type in NotificationTracker.WAITING_TYPES &&
            !matches(null, null, alert.profile, ids.toList(), alert.workRef, room, isWaiting = true)
        ) return false
        if (room != null) return room.equals(opened.roomId.clean(), ignoreCase = true)
        val surface = buildShown(opened.sessionIds, opened.profile, opened.workRef, null, null)
        return matchesSurface(surface, ids, alert.profile.clean(), alert.workRef.clean(), null)
    }

    private fun buildShown(
        ids: Collection<String>,
        profile: String?,
        workRef: String?,
        dashboardId: String?,
        owner: Any?,
    ): Shown? {
        val cleanIds = ids.cleanSet()
        val cleanWork = workRef.clean()
        return if (cleanIds.isEmpty() && cleanWork == null) {
            null
        } else {
            Shown(cleanIds, profile.clean(), cleanWork, dashboardId.clean(), owner)
        }
    }

    private fun matchesDashboard(incoming: String?, onScreen: String?): Boolean =
        incoming == null || onScreen == null || incoming.equals(onScreen, ignoreCase = true)

    private fun matchesSurface(
        surface: Shown?,
        incomingIds: Set<String>,
        profile: String?,
        workRef: String?,
        dashboardId: String?,
    ): Boolean {
        if (surface == null) return false
        if (!matchesDashboard(dashboardId, surface.dashboardId)) return false
        if (profile != null && surface.profile != null && !profile.equals(surface.profile, ignoreCase = true)) return false
        return incomingIds.any { it in surface.sessionIds } ||
            (workRef != null && surface.workRef != null && workRef.equals(surface.workRef, ignoreCase = true))
    }
}

/**
 * Draws a delivered push: evaluates its envelope, writes the title and body
 * the way iOS `ConduitNotificationService/NotificationService.swift` does, and
 * posts it on the approvals, replies, or passive channel.
 *
 * A push that doesn't verify shows generic text and routes nowhere; one that
 * verifies (or a keyless pairing's plaintext) carries the chat its tap opens.
 */
class PushNotifier(
    private val context: Context,
    private val store: PushStore,
    private val seen: SeenStore,
    sharedPollMemory: DirectPollMemory? = null,
    private val avatarCache: NotificationAvatarCache? = null,
    /** Supplies the currently signed-in dashboard ID to stamp onto background action intents. */
    private val dashboardIdProvider: () -> String? = { null },
    /** Supplies the currently signed-in dashboard scope for avatar cache lookup. */
    private val dashboardScopeProvider: () -> String = { "" },
    /** Wakes phone sync immediately when a verified `phone.changes` push arrives. */
    private val onPhoneChangesPush: () -> Unit = {},
    /** Whether the main Conduit app is open and unlocked in the foreground (matches iOS foreground push suppression). */
    private val isAppInForeground: () -> Boolean = { false },
    /** Supplies canonical Bot Chat session IDs for [profile] so Bot Chat and workstreams share one conversation. */
    private val canonicalBotChatIdsProvider: (profile: String) -> Set<String> = { emptySet() },
    /** Returns true when any ID in [sessionIds] belongs to a workstream of [profile]. */
    private val isWorkstreamSessionProvider: (profile: String, sessionIds: Set<String>) -> Boolean = { _, _ -> false },
    /** Supplies the display name for [profile] when a notification payload omits `profile_name`. */
    private val profileNameProvider: (profile: String) -> String? = { null },
    /** Told when a chat or room is opened, so the Direct watcher can settle an alert it holds for it (#597). */
    private val onChatOpened: (OpenedChat) -> Unit = {},
) {
    private val pollMemory: DirectPollMemory = sharedPollMemory ?: DirectPollMemory(store)
    private val deliverLock = Any()

    /** Tracks active notifications for read-clearing, room collapse, and badge counts. */
    val tracker = NotificationTracker()

    /** Rings the phone for a verified call from Hermes (Settings > Calls from Hermes). */
    private val incomingCalls by lazy { app.conduit.android.calls.IncomingCalls(context) }

    /** Clears notifications for a chat/workstream; keeps waiting alerts unless [includeWaiting] is true. */
    fun clearForChat(
        profile: String?,
        sessionIds: Collection<String>,
        workRef: String? = null,
        includeWaiting: Boolean = false,
    ) = cancelTrackedKeys {
        onChatOpened(OpenedChat(profile, sessionIds, workRef, includeWaiting = includeWaiting))
        val effectiveProfile = profile.clean() ?: DirectHostPushWatcher.DEFAULT_PROFILE
        val cleanSessions = sessionIds.cleanSet()
        val botKey = if (cleanSessions.any { it in canonicalBotChatIdsProvider(effectiveProfile) }) {
            NotificationTracker.botConversationKey(effectiveProfile)
        } else null
        tracker.takeForChatKeys(profile, cleanSessions, workRef, includeWaiting, dashboardIdProvider(), botKey)
    }

    /** Cancels active outbox failure notifications (for [dashboardId], or all dashboards when null). */
    fun clearOutboxFailures(dashboardId: String? = null) = cancelTrackedKeys {
        tracker.takeMatchingKeys { entry ->
            entry.type == TYPE_OUTBOX_FAILED &&
                (dashboardId == null || entry.matchesDashboard(dashboardId))
        }
    }

    /** Clears pending approval (and `approval.not_sent`) notifications once answered or settled. */
    fun clearApproval(
        profile: String? = null,
        sessionIds: Collection<String> = emptyList(),
        workRef: String? = null,
        roomId: String? = null,
        requestId: String? = null,
        excludeWorkstreams: Boolean = false,
    ) = cancelTracked {
        tracker.takeApprovals(profile, sessionIds, workRef, roomId, requestId, excludeWorkstreams, dashboardIdProvider())
    }

    /** Clears in-chat clarify `input.needed` notifications once answered, expired, or settled. */
    fun clearClarify(profile: String?, sessionIds: Collection<String>, requestId: String? = null) =
        cancelTracked { tracker.takeClarifies(profile, sessionIds, requestId, dashboardIdProvider()) }

    /** Clears an "Asked you" coordination question notification once answered or dismissed. */
    fun clearQuestion(profile: String?, questionId: String) =
        cancelTracked { tracker.takeQuestion(profile, questionId, dashboardIdProvider()) }

    /** Clears notifications for workstream [workRef]; optionally includes its standalone workstream wait. */
    fun clearForWorkstream(
        profile: String?,
        workRef: String,
        sessionIds: Collection<String> = emptyList(),
        includeWorkWait: Boolean = false,
    ) = cancelTrackedKeys { tracker.takeForWorkstreamKeys(profile, workRef, sessionIds, includeWorkWait, dashboardIdProvider()) }

    /** Clears notifications for group room [roomId]: non-waiting on view, invites-only on answer, all on disband. */
    fun clearForRoom(roomId: String, includeWaiting: Boolean = false, invitesOnly: Boolean = false) =
        cancelTracked {
            onChatOpened(OpenedChat(profile = null, roomId = roomId, includeWaiting = includeWaiting, invitesOnly = invitesOnly))
            tracker.takeForRoom(roomId, includeWaiting, invitesOnly, dashboardIdProvider())
        }

    /** Clears Pulse notifications (`pulse.*`, quiet-retry, and Pulse home-chat replies) once Pulse is opened. */
    fun clearForPulse(homeChatId: String? = null, profile: String? = null) =
        cancelTracked { tracker.takeForPulse(homeChatId, profile, dashboardIdProvider()) }

    private fun cancelTracked(selectIds: () -> List<Int>) =
        cancelTrackedKeys { selectIds().map { NotificationTracker.NotificationKey(it) } }

    private fun cancelTrackedKeys(selectKeys: () -> List<NotificationTracker.NotificationKey>) {
        reconcileTracker()
        val toCancel = selectKeys()
        if (toCancel.isEmpty()) return
        val compat = NotificationManagerCompat.from(context)
        toCancel.forEach { key ->
            if (key.tag != null) compat.cancel(key.tag, key.id) else compat.cancel(key.id)
        }
    }

    private fun reconcileTracker() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val activeSbns = runCatching { manager.activeNotifications }.getOrNull() ?: return
        tracker.reconcileKeys(
            activeKeys = activeSbns.mapTo(HashSet()) { NotificationTracker.NotificationKey(it.id, it.tag.clean()) },
            hydrated = activeSbns.mapNotNull { sbn ->
                sbn.notification?.extras?.let { entryFromExtras(sbn.id, it, sbn.tag) }
            },
        )
    }

    private fun claimCallRing(ring: app.conduit.android.calls.IncomingCalls.Ring): Boolean {
        val callId = ring.call.id
        return callId.isEmpty() || pollMemory.claim(DirectHostPushWatcher.callRingClaimKey(callId))
    }

    private fun feedReportKey(routing: JsonObject?): String? =
        (routing?.get("feed") as? JsonObject)?.string("report")?.let(DirectHostPushWatcher::feedReportClaimKey)

    /** False once Direct Connection has notified the same feed report. */
    private fun claimFeedReport(routing: JsonObject?): Boolean = feedReportKey(routing)?.let(pollMemory::claim) ?: true

    /** One `data` push from FCM or UnifiedPush: `payload` is the APNs-shaped JSON, beside the relay's routing fields. */
    fun handle(payload: JsonObject, collapseId: String?) {
        val storedPrefs = store.notificationPreferences
        val preferences = (store.registration?.preferences ?: storedPrefs.withDetail(store.notificationDetail))
        if (!storedPrefs.enabled || !preferences.enabled) return
        val stub = NotificationE2E.routingStub(payload)
        val type = stub?.string("type")?.trim()?.takeIf { it.isNotEmpty() }
        val level = stub?.string("level")?.trim()?.takeIf { it.isNotEmpty() }
        if (!storedPrefs.allows(type) || !preferences.allows(type)) return

        val evaluation = try {
            NotificationE2E.evaluate(
                userInfo = payload,
                records = store.keyRecords(),
                knownGatewayIds = store.knownGatewayIds,
                keysProvisioned = store.keysProvisioned,
            )
        } catch (_: Throwable) {
            NotificationE2E.Evaluation.Untrusted(type)
        }

        when (evaluation) {
            is NotificationE2E.Evaluation.Legacy -> {
                val alert = alert(payload)
                val routingPayload = NotificationE2E.plaintextRouting(payload)
                val routing = routingPayload.takeIf { it.isNotEmpty() }
                if (!claimFeedReport(routing)) return
                deliver(
                    type = type,
                    title = alert.first,
                    subtitle = alert.second,
                    body = alert.third,
                    routing = routing,
                    collapseId = collapseId,
                    threadId = threadId(payload),
                    category = NotificationActions.category(
                        type = type,
                        decision = routingPayload["decision"] as? JsonObject,
                        verified = false,
                        showsPreviews = false,
                    ),
                    payload = payload,
                    senderName = resolveSenderName(routingPayload.string("profile"), routingPayload.string("profile_name")),
                    level = level,
                    place = routingPayload.string("place"),
                    detail = detailFor(preferences),
                )
            }
            is NotificationE2E.Evaluation.Untrusted -> {
                val generic = NotificationCopy.generic(type)
                deliver(
                    type = type,
                    title = generic.title.orEmpty(),
                    subtitle = null,
                    body = generic.body.orEmpty(),
                    routing = null,
                    collapseId = collapseId,
                    threadId = null,
                )
            }
            is NotificationE2E.Evaluation.Verified -> {
                if (!seen.insert(evaluation.envelope.replayKey, "delivered")) {
                    val generic = NotificationCopy.generic(evaluation.type)
                    deliver(
                        type = evaluation.type,
                        title = generic.title.orEmpty(),
                        subtitle = null,
                        body = generic.body.orEmpty(),
                        routing = null,
                        collapseId = collapseId,
                        threadId = null,
                    )
                    return
                }
                val content = evaluation.content
                // Relay E2E Pulse pushes arrive with outer `type = response.ready` and inner `title_label = pulse.*`:
                // honor the user's Pulse/per-type preference after decryption as well.
                val innerLabel = content.string("title_label")
                if (!storedPrefs.allows(innerLabel) || !preferences.allows(innerLabel)) return

                val named = NotificationCopy.preview(content)
                val generic = NotificationCopy.generic(evaluation.type, NotificationCopy.botName(content))
                var title = generic.title.orEmpty()
                var subtitle: String? = null
                var body = generic.body.orEmpty()
                if (preferences.showPreviews) {
                    named.title?.let { title = it }
                    named.subtitle?.let { subtitle = it }
                    named.body?.let { body = it }
                } else if (preferences.showChatNames) {
                    val names = NotificationCopy.chatNames(content)
                    names.title?.let { title = it }
                    names.subtitle?.let { subtitle = it }
                }
                val routing = evaluation.routingPayload()
                if (!claimFeedReport(routing)) return
                if (evaluation.type == "phone.changes") {
                    onPhoneChangesPush()
                }
                if (evaluation.type == "call.requested") {
                    val ring = app.conduit.android.calls.IncomingCalls.ringFor(content, routing, payload, preferences.showPreviews)
                    if (ring != null && !claimCallRing(ring)) return
                    if (ring != null && incomingCalls.handle(ring)) return
                }
                val decision = content["decision"] as? JsonObject
                var category = NotificationActions.category(
                    type = evaluation.type,
                    decision = decision,
                    verified = true,
                    showsPreviews = preferences.showPreviews,
                )
                if (category == NotificationActions.approvalCategory) {
                    NotificationActions.shownCommand(decision)?.let {
                        body = NotificationActions.body(description = body, command = it.command)
                    }
                }
                if (category == null && NotificationActions.isPulseType(innerLabel)) {
                    category = NotificationActions.pulseCategory
                }
                if (category == null && NotificationActions.offersReply(
                        type = evaluation.type,
                        sessionId = (routing["session_id"] as? JsonPrimitive)?.contentOrNull,
                        roomId = NotificationActions.roomId(routing),
                    )
                ) {
                    category = NotificationActions.replyCategory
                }
                deliver(
                    type = evaluation.type,
                    title = title,
                    subtitle = subtitle,
                    body = body,
                    routing = routing,
                    collapseId = collapseId,
                    threadId = threadId(payload),
                    category = category,
                    payload = payload,
                    level = content.string("level") ?: level,
                    trackedType = if (NotificationActions.isPulseType(innerLabel)) innerLabel else evaluation.type,
                    senderName = NotificationCopy.botName(content),
                    isBotChat = content.string("session_title").equals(BotMode.CANONICAL_CHAT_TITLE, ignoreCase = true),
                    place = content.string("place"),
                    detail = detailFor(preferences),
                )
            }
        }
    }

    /**
     * Posts a local notification discovered via Direct Connection, honoring
     * per-type preferences, lock-screen privacy level, inline actions, bot
     * avatars, interruption channels, group-room collapse, and visible-chat suppression.
     */
    fun postDirectNotification(alert: DirectAlert) {
        if (!store.notificationPreferences.allows(alert.type)) return
        val detail = store.notificationDetail
        val formatted = formatDirectAlert(alert, detail)
        val routing = directRouting(alert)
        // Claimed only once shown: a report that failed to post is tried again on the next sweep.
        val feedReport = feedReportKey(routing)
        if (feedReport != null && pollMemory.hasSeen(feedReport)) return
        if (alert.type == "phone.changes") {
            onPhoneChangesPush()
        }
        if (alert.type == "call.requested") {
            val content = buildJsonObject {
                alert.profile?.let { put("profile", it) }
                alert.profileName?.let { put("profile_name", it) }
                alert.call?.let { put("call", it) }
            }
            val payload = alert.sentAtSeconds?.let { sentAt ->
                buildJsonObject { put("conduit", buildJsonObject { put("sent_at", sentAt) }) }
            } ?: JsonObject(emptyMap())
            val ring = app.conduit.android.calls.IncomingCalls.ringFor(
                content,
                routing,
                payload,
                detail == NotificationDetail.Previews,
            )
            if (ring != null && !claimCallRing(ring)) return
            if (ring != null && incomingCalls.handle(ring)) return
        }

        val showsPreviews = detail == NotificationDetail.Previews
        var body = formatted.body.orEmpty()
        val directCategory = when {
            alert.allowsPushAnswers -> {
                val cat = NotificationActions.directApprovalCategory(alert.command, showsPreviews)
                if (cat == NotificationActions.approvalCategory && !alert.command.isNullOrBlank()) {
                    body = NotificationActions.body(description = body, command = alert.command)
                }
                cat
            }
            NotificationActions.isPulseType(alert.type) -> NotificationActions.pulseCategory
            alert.canReply -> NotificationActions.replyCategory
            else -> null
        }

        deliver(
            type = alert.type,
            title = formatted.title.orEmpty(),
            subtitle = formatted.subtitle,
            body = body,
            routing = routing,
            collapseId = alert.collapseId ?: alert.id,
            threadId = alert.roomId?.let { "room:$it" } ?: alert.sessionId ?: alert.durableSessionId,
            category = directCategory,
            directAlert = alert,
            level = alert.level,
            senderName = resolveSenderName(alert.profile, alert.profileName),
            isBotChat = alert.isBotChat,
            place = alert.place,
            detail = detail,
        )
        feedReport?.let(pollMemory::claim)
    }

    private fun directRouting(alert: DirectAlert): JsonObject = buildJsonObject {
        put("type", alert.type)
        if (alert.type == "call.requested" || alert.type == "feed.report") alert.dashboardId?.let { put("dashboard_id", it) }
        alert.sessionId?.let { put("session_id", it) }
        alert.durableSessionId?.let { put("stored_session_id", it) }
        alert.profile?.let { put("profile", it) }
        alert.room?.let { put("room", it) } ?: alert.roomId?.let { put("room", it) }
        alert.feed?.let { put("feed", it) }
        alert.decision?.let { put("decision", it) }
        alert.call?.let { put("call", it) }
        if (alert.sessionIds.isNotEmpty()) {
            put("session_ids", buildJsonArray { alert.sessionIds.forEach { add(JsonPrimitive(it)) } })
        }
        alert.workRef?.let { put("work", it) }
        alert.waitId?.let { put("wait_id", it) }
        alert.waitKind?.let { put("wait_kind", it) }
        alert.command?.let { put("command", it) }
        alert.body?.let { put("summary", it) }
    }

    /**
     * Whether the app is in use on another screen than [alert]'s own chat, so [postDirectNotification]
     * would pass it over. A Direct alert counts as seen only when its chat is on screen (#344, #597): the
     * watcher keeps this one unclaimed and it shows once the app is left, if still unseen.
     */
    fun holdsForForeground(alert: DirectAlert): Boolean {
        // A call rings, and a phone change syncs, whatever is on screen.
        if (alert.type == "call.requested" || alert.type == "phone.changes" || !isAppInForeground() || !store.notificationPreferences.allows(alert.type)) return false
        val routing = directRouting(alert)
        val dashboardId = routing.string("dashboard_id").clean() ?: dashboardIdProvider().clean()
        return sameDashboard(dashboardId) && !chatOnScreen(alert.type, routing, trackedSessionIds(routing), dashboardId)
    }

    private fun sameDashboard(trackedDashboardId: String?): Boolean {
        val active = dashboardIdProvider().clean()
        return trackedDashboardId == null || active == null || trackedDashboardId.equals(active, ignoreCase = true)
    }

    private fun trackedSessionIds(routing: JsonObject?): Set<String> {
        val decision = routing?.get("decision") as? JsonObject
        return (
            listOfNotNull(
                routing?.string("session_id"),
                routing?.string("stored_session_id"),
                routing?.string("session_key"),
                routing?.string("chat_id"),
                decision?.string("session_key"),
            ) + routing.stringArray("session_ids") + (routing?.get("call") as? JsonObject).stringArray("session_ids")
            ).cleanSet()
    }

    /** Whether the chat, work or room [routing] names is the one on screen now, or the assistant's behind the other apps. */
    private fun chatOnScreen(trackedType: String?, routing: JsonObject?, sessions: Set<String>, dashboardId: String?): Boolean {
        if (routing == null) return false
        val profile = routing.string("profile").clean()
        val roomId = (NotificationActions.roomId(routing) ?: routing.string("room")).clean()
        val isWaiting = trackedType in NotificationTracker.WAITING_TYPES
        return VisibleChat.matches(
            sessionId = null,
            storedSessionId = null,
            profile = profile,
            alternateSessionIds = sessions.toList(),
            workRef = routing.string("work").clean(),
            roomId = roomId,
            dashboardId = dashboardId,
            isWaiting = isWaiting,
        ) || (roomId == null && VisibleChat.isToldAway(sessions, profile, dashboardId, isWaiting))
    }

    /** Posts a silent retry notification when Pulse "Quiet for today" failed offline. */
    fun postPulseQuietRetry() {
        val id = NotificationActions.pulseQuietRetryId
        postSimpleNotification(
            notificationId = id,
            channel = CHANNEL_PASSIVE,
            title = tr("Couldn't quiet Pulse"),
            body = tr("Tap to open Pulse and try again."),
            tap = PushTap(sessionId = NotificationActions.SURFACE_SESSION_ID, profile = null, type = "pulse.noticed"),
            bigText = false,
            trackedEntry = NotificationTracker.ActiveEntry(
                notificationId = id,
                type = "pulse.noticed",
                profile = null,
                dashboardId = dashboardIdProvider(),
            ),
        )
    }

    /** Posts a local test notification so the user can verify permissions, sound, and channels immediately. */
    fun sendLocalTestNotification(): Boolean = postSimpleNotification(
        notificationId = LOCAL_TEST_NOTIFICATION_ID,
        channel = CHANNEL_REPLIES,
        title = tr("Conduit notifications work"),
        body = tr("This is a local test notification from Conduit."),
        tap = null,
        bigText = true,
    )

    /** The notification saying an answer from a notification didn't go (one per chat/room). */
    fun postApprovalNotSent(
        copy: NotificationActions.NotSent,
        tap: PushTap?,
        sessionId: String?,
        roomId: String? = null,
        dashboardId: String? = null,
    ) {
        val id = NotificationActions.notSentId(sessionId ?: roomId ?: tap?.sessionId)
        val entry = NotificationTracker.ActiveEntry(
            notificationId = id,
            type = NotificationTracker.TYPE_APPROVAL_NOT_SENT,
            profile = tap?.profile,
            sessionIds = tap.sessionIds(sessionId).toSet(),
            roomId = roomId,
            workRef = tap?.workRef,
            dashboardId = dashboardId ?: dashboardIdProvider(),
        )
        postSimpleNotification(
            notificationId = id,
            channel = CHANNEL_APPROVALS,
            title = copy.title,
            body = copy.body,
            tap = tap,
            bigText = true,
            trackedEntry = entry,
        )
    }

    /** Posts a local notification when a background outbox send fails permanently (not gated on remote push). */
    fun postOutboxFailure(sessionKey: String, entry: HeldSends.Held, errorMessage: String): Boolean {
        val notificationId = OUTBOX_FAILURE_NOTIFICATION_ID
        val notificationTag = outboxFailureTag(entry.id)
        val dashboardId = entry.dashboardId ?: dashboardIdProvider()
        val copy = formatOutboxFailure(entry, errorMessage, store.notificationDetail)
        val retryIntent = outboxRetryIntent(context, sessionKey, entry, dashboardId, notificationId, notificationTag)
        val retryPending = PendingIntent.getBroadcast(
            context,
            outboxPendingRequestCode(entry.id, 1),
            retryIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return postSimpleNotification(
            notificationId = notificationId,
            notificationTag = notificationTag,
            channel = CHANNEL_REPLIES,
            title = copy.title.orEmpty(),
            body = copy.body.orEmpty(),
            tap = PushTap(sessionId = sessionKey, profile = entry.profile),
            bigText = true,
            trackedEntry = NotificationTracker.ActiveEntry(
                notificationId = notificationId,
                type = TYPE_OUTBOX_FAILED,
                profile = entry.profile,
                sessionIds = setOf(sessionKey),
                dashboardId = dashboardId,
                tag = notificationTag,
            ),
            action = NotificationCompat.Action.Builder(app.conduit.android.R.drawable.ic_stat_conduit, tr("Retry"), retryPending).build(),
        )
    }

    private fun postSimpleNotification(
        notificationId: Int,
        channel: String,
        title: String,
        body: String,
        tap: PushTap?,
        bigText: Boolean,
        trackedEntry: NotificationTracker.ActiveEntry? = null,
        action: NotificationCompat.Action? = null,
        notificationTag: String? = null,
    ): Boolean {
        ensureChannels()
        trackedEntry?.let(tracker::record)
        val pendingIntent = context.notificationTapIntent(notificationId, tap, notificationTag)
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(app.conduit.android.R.drawable.ic_stat_conduit)
            .setLargeIcon(largeIcon)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setWhen(System.currentTimeMillis())
        trackedEntry?.let { builder.addExtras(buildTrackingExtras(it)) }
        if (bigText) builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
        action?.let(builder::addAction)
        return try {
            val compat = NotificationManagerCompat.from(context)
            if (notificationTag != null) compat.notify(notificationTag, notificationId, builder.build())
            else compat.notify(notificationId, builder.build())
            true
        } catch (_: SecurityException) {
            trackedEntry?.let { tracker.remove(notificationId, notificationTag) }
            false
        }
    }

    private fun alert(payload: JsonObject): Triple<String, String?, String> {
        val aps = payload["aps"] as? JsonObject
        val alert = aps?.get("alert") as? JsonObject
        val title = alert?.string("title") ?: tr("Response ready")
        val subtitle = alert?.string("subtitle")
        val body = alert?.string("body") ?: ""
        return Triple(title, subtitle, body)
    }

    private fun threadId(payload: JsonObject): String? =
        ((payload["aps"] as? JsonObject)?.get("thread-id") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }

    private fun deliver(
        type: String?,
        title: String,
        subtitle: String?,
        body: String,
        routing: JsonObject?,
        collapseId: String?,
        threadId: String?,
        category: String? = null,
        payload: JsonObject? = null,
        directAlert: DirectAlert? = null,
        level: String? = null,
        trackedType: String? = type,
        senderName: String? = null,
        isBotChat: Boolean = false,
        place: String? = null,
        detail: NotificationDetail = NotificationDetail.ChatNames,
    ) {
        val decisionObj = routing?.get("decision") as? JsonObject
        val profile = routing?.string("profile").clean()
        val effectiveProfile = profile ?: DirectHostPushWatcher.DEFAULT_PROFILE
        val roomId = (NotificationActions.roomId(routing) ?: routing?.string("room")).clean()
        val workRef = routing?.string("work").clean()
        val trackedDashboardId = routing?.string("dashboard_id").clean()
            ?: if (directAlert != null) dashboardIdProvider().clean() else null
        val waitId = (
            routing?.string("wait_id")
                ?: decisionObj?.string("request_id")
                ?: routing?.string("request_id")
                ?: routing?.string("question_id")
            ).clean()
        val waitKind = (
            routing?.string("wait_kind")
                ?: when {
                    type == "approval.needed" -> NotificationTracker.WAIT_KIND_APPROVAL
                    type == "input.needed" && routing?.string("question_id") != null -> NotificationTracker.WAIT_KIND_ASKED
                    type == "input.needed" && decisionObj?.string("kind") == "clarify" -> NotificationTracker.WAIT_KIND_CLARIFY
                    else -> null
                }
            ).clean()
        val trackedSessions = trackedSessionIds(routing)
        if (isAppInForeground() && sameDashboard(trackedDashboardId) && type != "call.requested") return
        if (chatOnScreen(trackedType, routing, trackedSessions, trackedDashboardId)) return
        val tap = routing?.let { routed -> NotificationActions.routingTap(routed) }
        val channel = channelFor(type, level)
        ensureChannels()

        synchronized(deliverLock) {
            reconcileTracker()
            val isConversation = routing != null && trackedType in NotificationTracker.CONVERSATION_GROUP_TYPES
            val isWorkstream = routing != null && roomId == null && (
                workRef != null || trackedType == "background_task.finished" ||
                    (place != null && WORK_REF_PATTERN.matches(place.trim())) ||
                    isWorkstreamSessionProvider(effectiveProfile, trackedSessions)
                )
            val isBotConv = routing != null && roomId == null && (
                isBotChat || isWorkstream ||
                    trackedSessions.any { it in canonicalBotChatIdsProvider(effectiveProfile) } ||
                    (isConversation && trackedSessions.isEmpty())
                )
            val conversationKey = when {
                routing == null -> null
                roomId != null || isBotConv -> NotificationTracker.conversationKeyFor(effectiveProfile, roomId, trackedSessions, isBotConv)
                isConversation -> tracker.findActiveChatKey(trackedDashboardId, profile, trackedSessions)
                    ?: NotificationTracker.conversationKeyFor(effectiveProfile, null, trackedSessions, false)
                else -> null
            }
            val groupedKey = conversationKey?.takeIf { isConversation }
            val notificationId = NotificationTracker.notificationIdFor(type, collapseId, threadId, roomId, groupedKey, trackedDashboardId)
            val entry = tracker.record(
                NotificationTracker.ActiveEntry(
                    notificationId, trackedType, profile, trackedSessions, roomId, workRef,
                    waitId, waitKind, trackedDashboardId, conversationKey = conversationKey,
                    workRefs = listOfNotNull(workRef).toSet(),
                ),
                mergeExisting = groupedKey != null,
            )
            val badgeCount = tracker.badgeCount(store.badgeMode)
            val showNames = detail != NotificationDetail.Generic
            val avatarProfile = directAlert?.avatarProfile ?: profile ?: effectiveProfile.takeIf { isConversation && roomId == null }
            val senderIcon = if (showNames) avatarCache?.get(avatarProfile, scope = dashboardScopeProvider()) ?: largeIcon else largeIcon
            val pendingIntent = context.notificationTapIntent(notificationId, tap)
            val trackingExtras = buildTrackingExtras(entry).apply { putInt(EXTRA_TRACK_DETAIL, detail.ordinal) }
            val nowMs = System.currentTimeMillis()
            // A report can wait for the next check; its notification says when it was filed.
            val filedAtMs = directAlert?.sentAtSeconds?.takeIf { type == "feed.report" }?.let { (it * 1000).toLong() }
            val builder = NotificationCompat.Builder(context, channel)
                .setSmallIcon(app.conduit.android.R.drawable.ic_stat_conduit)
                .setLargeIcon(senderIcon)
                .setContentTitle(title)
                .setContentText(body)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .addExtras(trackingExtras)
                .setWhen(filedAtMs?.coerceAtMost(nowMs) ?: nowMs)
            if (groupedKey != null) {
                val resolvedSender = if (showNames) senderName.clean() ?: resolveSenderName(profile, null) else NotificationCopy.mainBotName
                builder.setStyle(buildMessagingStyle(notificationId, effectiveProfile, resolvedSender, senderIcon, title, body, roomId, isBotConv, isWorkstream, place.clean(), detail, nowMs))
            } else {
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
                threadId?.let { builder.setGroup(it) }
            }
            if (badgeCount > 0) builder.setNumber(badgeCount)
            subtitle?.takeIf { it.isNotBlank() && groupedKey == null }?.let { builder.setSubText(it) }

            val actionDashboardId = routing?.string("dashboard_id") ?: dashboardIdProvider()
            when (category) {
                NotificationActions.approvalCategory, NotificationActions.rejectOnlyCategory -> {
                    val includeApprove = category == NotificationActions.approvalCategory
                    val fillExtras: (Intent.() -> Unit)? = when {
                        payload != null -> { { putExtra(EXTRA_PAYLOAD, payload.toString()) } }
                        directAlert != null -> { { putDirectApprovalExtras(directAlert, actionDashboardId) } }
                        else -> null
                    }
                    if (fillExtras != null) {
                        if (includeApprove) {
                            builder.addAction(buildApprovalAction(notificationId, approve = true, fillExtras = fillExtras))
                        }
                        builder.addAction(buildApprovalAction(notificationId, approve = false, fillExtras = fillExtras))
                    }
                    builder.addAction(
                        NotificationCompat.Action.Builder(
                            app.conduit.android.R.drawable.ic_stat_conduit,
                            NotificationActions.reviewTitle,
                            pendingIntent,
                        ).build(),
                    )
                }
                NotificationActions.replyCategory -> {
                    val replySession = routing?.string("session_id") ?: directAlert?.sessionId
                    val fillExtras: (Intent.() -> Unit)? = when {
                        payload != null -> { { putExtra(EXTRA_PAYLOAD, payload.toString()) } }
                        directAlert?.sessionId != null -> {
                            {
                                putExtra(ReplyActivity.EXTRA_DIRECT_REPLY, true)
                                putExtra(ReplyActivity.EXTRA_DIRECT_SESSION_ID, directAlert.sessionId)
                                directAlert.profile?.let { putExtra(ReplyActivity.EXTRA_DIRECT_PROFILE, it) }
                                actionDashboardId?.let { putExtra(ApprovalActionReceiver.EXTRA_DASHBOARD_ID, it) }
                            }
                        }
                        else -> null
                    }
                    if (fillExtras != null) {
                        builder.addAction(buildReplyAction(notificationId, replySession, fillExtras))
                    }
                }
                NotificationActions.pulseCategory -> {
                    builder.addAction(pulseQuietAction(notificationId, actionDashboardId))
                }
            }
            try {
                NotificationManagerCompat.from(context).notify(notificationId, builder.build())
            } catch (e: SecurityException) {
                // A feed report found here stays unclaimed, so the next sweep tries it again.
                if (type == "feed.report" && directAlert != null) throw e
            }
        }
    }

    private fun Intent.putDirectApprovalExtras(alert: DirectAlert, dashboardId: String?) {
        val sessionKey = (alert.decision?.get("session_key") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: alert.sessionId
            ?: alert.durableSessionId
        // Prefer host-supplied command_sha; otherwise hash the RAW untrimmed command.
        val commandSha = (alert.decision?.get("command_sha") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: alert.command?.takeIf { it.isNotBlank() }?.let { NotificationActions.commandSHA(it) }
        putExtra(ApprovalActionReceiver.EXTRA_DIRECT_APPROVAL, true)
        putExtra(ApprovalActionReceiver.EXTRA_DIRECT_ALERT_ID, alert.id)
        dashboardId?.let { putExtra(ApprovalActionReceiver.EXTRA_DASHBOARD_ID, it) }
        sessionKey?.let { putExtra(ApprovalActionReceiver.EXTRA_DIRECT_SESSION_ID, it) }
        alert.profile?.let { putExtra(ApprovalActionReceiver.EXTRA_DIRECT_PROFILE, it) }
        commandSha?.let { putExtra(ApprovalActionReceiver.EXTRA_DIRECT_COMMAND_SHA, it) }
        alert.roomId?.let { putExtra(ApprovalActionReceiver.EXTRA_ROOM_ID, it) }
        alert.roomApprovalRunId?.let { putExtra(ApprovalActionReceiver.EXTRA_ROOM_RUN_ID, it) }
        alert.roomApprovalRequestId?.let { putExtra(ApprovalActionReceiver.EXTRA_ROOM_REQUEST_ID, it) }
        alert.workRef?.let { putExtra(EXTRA_WORK_REF, it) }
        alert.waitId?.let { putExtra(ApprovalActionReceiver.EXTRA_DIRECT_WAIT_ID, it) }
    }

    private fun buildApprovalAction(
        notificationId: Int,
        approve: Boolean,
        fillExtras: Intent.() -> Unit,
    ): NotificationCompat.Action {
        val intent = Intent(context, ApprovalActionReceiver::class.java).apply {
            putExtra(EXTRA_NOTIFICATION_ID, notificationId)
            putExtra(ApprovalActionReceiver.EXTRA_APPROVE, approve)
            fillExtras()
        }
        val pending = PendingIntent.getBroadcast(
            context,
            actionRequestCode(notificationId, if (approve) 1 else 2),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Action.Builder(
            app.conduit.android.R.drawable.ic_stat_conduit,
            if (approve) NotificationActions.approveTitle else NotificationActions.rejectTitle,
            pending,
        )
            .setAuthenticationRequired(approve)
            .build()
    }

    private fun buildReplyAction(
        notificationId: Int,
        sessionKey: String?,
        fillExtras: Intent.() -> Unit,
    ): NotificationCompat.Action {
        val intent = Intent(context, ReplyActivity::class.java).apply {
            sessionKey.clean()?.let { data = Uri.parse("conduit://reply/${Uri.encode(it)}") }
            putExtra(EXTRA_NOTIFICATION_ID, notificationId)
            fillExtras()
        }
        val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pending = PendingIntent.getActivity(
            context,
            actionRequestCode(notificationId, 3),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or mutable,
        )
        val remoteInput = RemoteInput.Builder(ReplyActivity.RESULT_KEY)
            .setLabel(NotificationActions.replyPlaceholder)
            .build()
        return NotificationCompat.Action.Builder(
            app.conduit.android.R.drawable.ic_stat_conduit,
            NotificationActions.replyTitle,
            pending,
        )
            .addRemoteInput(remoteInput)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .build()
    }

    /** "Quiet for today" action on Pulse notifications (handled by [ApprovalActionReceiver]). */
    private fun pulseQuietAction(notificationId: Int, dashboardId: String?): NotificationCompat.Action {
        val intent = Intent(context, ApprovalActionReceiver::class.java).apply {
            putExtra(EXTRA_NOTIFICATION_ID, notificationId)
            putExtra(ApprovalActionReceiver.EXTRA_PULSE_QUIET, true)
            dashboardId?.let { putExtra(ApprovalActionReceiver.EXTRA_DASHBOARD_ID, it) }
        }
        val pending = PendingIntent.getBroadcast(
            context,
            actionRequestCode(notificationId, 4),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Action.Builder(
            app.conduit.android.R.drawable.ic_stat_conduit,
            NotificationActions.quietTodayTitle,
            pending,
        ).build()
    }

    private fun actionRequestCode(notificationId: Int, action: Int): Int =
        (notificationId * 31 + action) and 0x7fffffff

    private val largeIcon by lazy {
        android.graphics.BitmapFactory.decodeResource(context.resources, app.conduit.android.R.drawable.ic_notification_large)
    }

    private fun channelFor(type: String?, level: String? = null): String {
        when (level?.trim()?.lowercase()) {
            "time-sensitive" -> return CHANNEL_APPROVALS
            "passive" -> return CHANNEL_PASSIVE
        }
        return when (type) {
            "approval.needed", "input.needed", "call.requested", "phone.changes", "room.invite" -> CHANNEL_APPROVALS
            else -> CHANNEL_REPLIES
        }
    }

    /** Creates the notification channels once; an existing one keeps the person's own settings. */
    fun ensureChannels() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_APPROVALS) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_APPROVALS, "Approvals and questions", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Approvals, questions, and time-sensitive alerts from Hermes wait on you, so they interrupt."
                },
            )
        }
        if (manager.getNotificationChannel(CHANNEL_REPLIES) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_REPLIES, "Replies", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Replies, failures, Pulse updates, and finished tasks from Hermes."
                },
            )
        }
        if (manager.getNotificationChannel(CHANNEL_PASSIVE) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_PASSIVE, "Quiet updates", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Passive Pulse notices and informational Inbox feed reports delivered without sound."
                },
            )
        }
        if (manager.getNotificationChannel(CHANNEL_TURN_PROGRESS) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_TURN_PROGRESS,
                    tr("Turn progress"),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = tr("Live progress while Hermes works on a reply.")
                    setShowBadge(false)
                },
            )
        }
    }

    private fun detailFor(preferences: NotificationPreferences): NotificationDetail = when {
        preferences.showPreviews -> NotificationDetail.Previews
        preferences.showChatNames -> NotificationDetail.ChatNames
        else -> NotificationDetail.Generic
    }

    private fun resolveSenderName(profile: String?, explicitName: String?): String {
        val id = profile.clean() ?: DirectHostPushWatcher.DEFAULT_PROFILE
        val nonDefault = { name: String? -> name.clean()?.takeUnless { it.equals(DirectHostPushWatcher.DEFAULT_PROFILE, ignoreCase = true) } }
        return nonDefault(explicitName) ?: nonDefault(profileNameProvider(id))
            ?: if (id.equals(DirectHostPushWatcher.DEFAULT_PROFILE, ignoreCase = true)) NotificationCopy.mainBotName else id.replaceFirstChar(Char::uppercase)
    }

    private fun buildMessagingStyle(
        notificationId: Int,
        effectiveProfile: String,
        senderName: String,
        senderIcon: android.graphics.Bitmap,
        title: String,
        body: String,
        roomId: String?,
        isBotConv: Boolean,
        isWorkstream: Boolean,
        place: String?,
        detail: NotificationDetail,
        nowMs: Long,
    ): NotificationCompat.MessagingStyle {
        val showNames = detail != NotificationDetail.Generic
        // Every message carries the portrait: in shared memory they all use one copy.
        val portrait = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) senderIcon.asShared() else senderIcon
        val person = Person.Builder().setName(senderName).setKey("conduit:$effectiveProfile")
            .setIcon(IconCompat.createWithBitmap(portrait)).build()
        val style = NotificationCompat.MessagingStyle(Person.Builder().setName(tr("You")).build())
        style.setGroupConversation(roomId != null)
        when {
            roomId != null -> style.setConversationTitle(title.ifBlank { tr("Group room") })
            !isBotConv && showNames && title.isNotBlank() && !title.equals(senderName, ignoreCase = true) -> style.setConversationTitle(title)
        }
        val cleanBody = body.trim()
        val cleanTitle = title.trim()
        // A bot's grouped messages have no conversation title, so each names where it came from.
        val text = if (isBotConv && (isWorkstream || place != null) && showNames && cleanTitle.isNotEmpty() &&
            !cleanTitle.equals(senderName, ignoreCase = true) && cleanTitle !in GENERIC_CONVERSATION_TITLES
        ) {
            // A headline the bot wrote replaces the title, place included.
            val heading = if (place == null || cleanTitle.contains(place, ignoreCase = true)) cleanTitle else "$place · $cleanTitle"
            if (cleanBody.isEmpty()) heading else if (cleanBody.startsWith(heading, ignoreCase = true)) cleanBody else "$heading · $cleanBody"
        } else {
            cleanBody.ifEmpty { cleanTitle.ifEmpty { senderName } }
        }
        // Only carry prior stacked messages when their privacy level is not more permissive than the current one.
        val existing = runCatching { (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.activeNotifications }
            .getOrNull()?.firstOrNull { it.id == notificationId && it.tag == null }?.notification
        val prior = if (existing != null && existing.extras.getInt(EXTRA_TRACK_DETAIL, Int.MAX_VALUE) <= detail.ordinal) {
            runCatching { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(existing)?.messages.orEmpty() }.getOrDefault(emptyList())
        } else emptyList()
        // Refresh this sender's carried messages so a loaded, updated, or removed portrait replaces the old snapshot.
        val refreshed = prior.takeLast(MAX_CONVERSATION_MESSAGES - 1).map { msg ->
            if (msg.person?.key?.equals(person.key, ignoreCase = true) != true) msg
            else NotificationCompat.MessagingStyle.Message(msg.text, msg.timestamp, person).also { rebuilt ->
                val mime = msg.dataMimeType
                val uri = msg.dataUri
                if (mime != null && uri != null) rebuilt.setData(mime, uri)
            }
        }
        (refreshed + NotificationCompat.MessagingStyle.Message(text, nowMs, person)).forEach(style::addMessage)
        return style
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }

    private fun JsonObject?.stringArray(key: String): List<String> =
        (this?.get(key) as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull.clean()
        }

    companion object {
        const val EXTRA_SESSION_ID = "app.conduit.android.push.session_id"
        const val EXTRA_PROFILE = "app.conduit.android.push.profile"
        const val EXTRA_TYPE = "app.conduit.android.push.type"
        const val EXTRA_DURABLE_SESSION_ID = "app.conduit.android.push.durable_session_id"
        const val EXTRA_ALTERNATE_SESSION_IDS = "app.conduit.android.push.alternate_session_ids"
        const val EXTRA_HAS_DECISION = "app.conduit.android.push.has_decision"
        const val EXTRA_HAS_CALL = "app.conduit.android.push.has_call"
        const val EXTRA_WORK_REF = "app.conduit.android.push.work_ref"
        const val EXTRA_ROOM_ID = "app.conduit.android.push.room_id"
        const val EXTRA_DECISION = "app.conduit.android.push.decision"
        const val EXTRA_COMMAND = "app.conduit.android.push.command"
        const val EXTRA_DESCRIPTION = "app.conduit.android.push.description"
        const val EXTRA_FEED_ID = "app.conduit.android.push.feed_id"
        const val EXTRA_REPORT_ID = "app.conduit.android.push.report_id"
        const val EXTRA_TAP_DASHBOARD_ID = "app.conduit.android.push.tap_dashboard_id"
        const val EXTRA_PAYLOAD = "app.conduit.android.push.payload"
        const val EXTRA_NOTIFICATION_ID = "app.conduit.android.push.notification_id"
        const val EXTRA_NOTIFICATION_TAG = "app.conduit.android.push.notification_tag"

        private const val EXTRA_TRACK_SESSION_IDS = "app.conduit.android.push.track_session_ids"
        private const val EXTRA_TRACK_PROFILE = "app.conduit.android.push.track_profile"
        private const val EXTRA_TRACK_WAITING = "app.conduit.android.push.track_waiting"
        private const val EXTRA_TRACK_TYPE = "app.conduit.android.push.track_type"
        private const val EXTRA_TRACK_ROOM_ID = "app.conduit.android.push.track_room_id"
        private const val EXTRA_TRACK_WORK_REF = "app.conduit.android.push.track_work_ref"
        private const val EXTRA_TRACK_WAIT_ID = "app.conduit.android.push.track_wait_id"
        private const val EXTRA_TRACK_WAIT_KIND = "app.conduit.android.push.track_wait_kind"
        private const val EXTRA_TRACK_DASHBOARD_ID = "app.conduit.android.push.track_dashboard_id"
        private const val EXTRA_TRACK_CONVERSATION_KEY = "app.conduit.android.push.track_conversation_key"
        private const val EXTRA_TRACK_WORK_REFS = "app.conduit.android.push.track_work_refs"
        private const val EXTRA_TRACK_DETAIL = "app.conduit.android.push.track_detail"
        /** As many as Android keeps. Before Android 12 each message holds its own copy of the portrait, so fewer. */
        private val MAX_CONVERSATION_MESSAGES =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) NotificationCompat.MessagingStyle.MAXIMUM_RETAINED_MESSAGES else 8
        private val WORK_REF_PATTERN = Regex("^W[0-9]{1,6}$", RegexOption.IGNORE_CASE)
        private val GENERIC_CONVERSATION_TITLES: Set<String>
            get() = setOf(tr("Response ready"), tr("Background task finished"), tr("Task finished"), tr("Turn failed"))

        /** Builds the Bundle extras stamped on a notification so tracking survives process death. */
        internal fun buildTrackingExtras(entry: NotificationTracker.ActiveEntry): Bundle = Bundle().apply {
            val cleanType = entry.type.clean()
            val cleanSessions = entry.sessionIds.cleanSet()
            val cleanWorkRefs = entry.allWorkRefs
            putBoolean(EXTRA_TRACK_WAITING, cleanType in NotificationTracker.WAITING_TYPES)
            cleanType?.let { putString(EXTRA_TRACK_TYPE, it) }
            entry.profile.clean()?.let { putString(EXTRA_TRACK_PROFILE, it) }
            if (cleanSessions.isNotEmpty()) putStringArrayList(EXTRA_TRACK_SESSION_IDS, ArrayList(cleanSessions))
            entry.roomId.clean()?.let { putString(EXTRA_TRACK_ROOM_ID, it) }
            entry.workRef.clean()?.let { putString(EXTRA_TRACK_WORK_REF, it) }
            if (cleanWorkRefs.isNotEmpty()) putStringArrayList(EXTRA_TRACK_WORK_REFS, ArrayList(cleanWorkRefs))
            entry.waitId.clean()?.let { putString(EXTRA_TRACK_WAIT_ID, it) }
            entry.waitKind.clean()?.let { putString(EXTRA_TRACK_WAIT_KIND, it) }
            entry.dashboardId.clean()?.let { putString(EXTRA_TRACK_DASHBOARD_ID, it) }
            entry.conversationKey.clean()?.let { putString(EXTRA_TRACK_CONVERSATION_KEY, it) }
        }

        /** Reconstructs a tracked entry from an active Android notification's extras. */
        internal fun entryFromExtras(
            notificationId: Int,
            extras: Bundle,
            tag: String? = null,
        ): NotificationTracker.ActiveEntry? {
            val explicitType = extras.getString(EXTRA_TRACK_TYPE).clean()
            val sessions = extras.getStringArrayList(EXTRA_TRACK_SESSION_IDS).orEmpty().cleanSet()
            val roomId = extras.getString(EXTRA_TRACK_ROOM_ID).clean()
            val workRef = extras.getString(EXTRA_TRACK_WORK_REF).clean()
            val workRefs = (extras.getStringArrayList(EXTRA_TRACK_WORK_REFS).orEmpty() + listOfNotNull(workRef)).cleanSet()
            val waitId = extras.getString(EXTRA_TRACK_WAIT_ID).clean()
            val conversationKey = extras.getString(EXTRA_TRACK_CONVERSATION_KEY).clean()
            if (explicitType == null && sessions.isEmpty() && roomId == null && workRef == null &&
                workRefs.isEmpty() && waitId == null && conversationKey == null && !extras.containsKey(EXTRA_TRACK_WAITING)
            ) return null
            // Legacy pre-upgrade notifications preserve waiting vs non-waiting without misclassifying as approval.
            val type = explicitType ?: if (extras.getBoolean(EXTRA_TRACK_WAITING, false)) {
                NotificationTracker.TYPE_LEGACY_WAITING
            } else {
                "response.ready"
            }
            return NotificationTracker.ActiveEntry(
                notificationId = notificationId,
                type = type,
                profile = extras.getString(EXTRA_TRACK_PROFILE).clean(),
                sessionIds = sessions,
                roomId = roomId,
                workRef = workRef ?: workRefs.firstOrNull(),
                waitId = waitId,
                waitKind = extras.getString(EXTRA_TRACK_WAIT_KIND).clean(),
                dashboardId = extras.getString(EXTRA_TRACK_DASHBOARD_ID).clean(),
                tag = tag.clean(),
                conversationKey = conversationKey,
                workRefs = workRefs,
            )
        }

        private const val CHANNEL_APPROVALS = "approvals"
        private const val CHANNEL_REPLIES = "replies"
        private const val CHANNEL_PASSIVE = "passive"
        const val CHANNEL_TURN_PROGRESS = "turn_progress"
        const val TYPE_OUTBOX_FAILED = "outbox.failed"
        private const val LOCAL_TEST_NOTIFICATION_ID = 42199
        /** Dedicated notification id outside all existing ranges (LiveTurnController uses 46000..50095); paired with per-entry tags. */
        const val OUTBOX_FAILURE_NOTIFICATION_ID = 54_000

        /** Collision-free tag per failed outbox entry. */
        internal fun outboxFailureTag(entryId: String): String = "outbox:$entryId"

        internal fun outboxPendingRequestCode(entryId: String, salt: Int): Int =
            ((entryId.hashCode() * 31) + salt) and 0x7fffffff

        /** Builds a Retry broadcast intent with a unique URI so `FLAG_UPDATE_CURRENT` never clobbers another entry. */
        internal fun outboxRetryIntent(
            context: Context,
            sessionKey: String,
            entry: HeldSends.Held,
            dashboardId: String?,
            notificationId: Int = OUTBOX_FAILURE_NOTIFICATION_ID,
            notificationTag: String = outboxFailureTag(entry.id),
        ): Intent = Intent(context, OutboxRetryReceiver::class.java).apply {
            data = Uri.parse("conduit://outbox-retry/${Uri.encode(entry.id)}")
            putExtra(EXTRA_NOTIFICATION_ID, notificationId)
            putExtra(EXTRA_NOTIFICATION_TAG, notificationTag)
            putExtra(OutboxRetryReceiver.EXTRA_SESSION_KEY, sessionKey)
            putExtra(OutboxRetryReceiver.EXTRA_ENTRY_ID, entry.id)
            dashboardId?.let { putExtra(OutboxRetryReceiver.EXTRA_DASHBOARD_ID, it) }
            entry.dashboard?.let { putExtra(OutboxRetryReceiver.EXTRA_DASHBOARD_SCOPE, it) }
        }

        /** Formats an outbox send-failure notification honoring [NotificationDetail] privacy. */
        internal fun formatOutboxFailure(
            entry: HeldSends.Held,
            errorMessage: String,
            detail: NotificationDetail,
        ): NotificationCopy.Preview {
            val chatLabel = entry.chatTitle?.trim()?.takeIf { it.isNotEmpty() }
                ?: entry.botDisplayName?.trim()?.takeIf { it.isNotEmpty() }
            val fallback = tr("Message not sent")
            return when (detail) {
                NotificationDetail.Generic -> NotificationCopy.Preview(fallback, body = tr("Open Conduit to review and retry."))
                NotificationDetail.ChatNames -> NotificationCopy.Preview(chatLabel ?: fallback, body = tr("Message failed to send. Tap to review or retry."))
                NotificationDetail.Previews -> NotificationCopy.Preview(
                    chatLabel ?: fallback,
                    body = errorMessage.trim().ifEmpty { tr("Message failed to send.") }.take(140),
                )
            }
        }

        /**
         * Formats a [DirectAlert] for the given [NotificationDetail] lock-screen
         * privacy level. Pure Kotlin so lock-screen privacy is JVM-testable.
         */
        fun formatDirectAlert(alert: DirectAlert, detail: NotificationDetail): NotificationCopy.Preview {
            val content = buildJsonObject {
                put("title_label", alert.type)
                alert.title?.let { put("title", it) }
                alert.headline?.let { put("headline", it) }
                alert.body?.let { put("body", it) }
                alert.sessionTitle?.let { put("session_title", it) }
                alert.profile?.let { put("profile", it) }
                alert.profileName?.let { put("profile_name", it) }
                alert.place?.let { put("place", it) }
                alert.pulseCount?.let { put("count", it) }
                if (alert.isPrivatePulse) put("private", true)
                alert.call?.let { put("call", it) }
                alert.room?.let { put("room", it) }
                alert.feed?.let { put("feed", it) }
            }
            val isPulse = alert.type.startsWith("pulse.")
            val botName = NotificationCopy.botName(content)
            val generic = if (isPulse) {
                NotificationCopy.Preview(
                    title = tr("Pulse"),
                    body = tr("Pulse has something for you."),
                )
            } else {
                NotificationCopy.generic(alert.type, botName)
            }

            return when (detail) {
                NotificationDetail.Generic -> NotificationCopy.Preview(
                    title = generic.title.orEmpty(),
                    subtitle = null,
                    body = generic.body.orEmpty(),
                )
                NotificationDetail.ChatNames -> {
                    if (isPulse) {
                        val pulseTitle = tr("Pulse")
                        NotificationCopy.Preview(
                            title = pulseTitle,
                            subtitle = NotificationCopy.profileLine(content, pulseTitle),
                            body = tr("Pulse has something for you."),
                        )
                    } else {
                        val names = NotificationCopy.chatNames(content)
                        NotificationCopy.Preview(
                            title = names.title ?: generic.title.orEmpty(),
                            subtitle = names.subtitle,
                            body = generic.body.orEmpty(),
                        )
                    }
                }
                NotificationDetail.Previews -> {
                    if (alert.isPrivatePulse) {
                        val pulseTitle = generic.title.orEmpty()
                        NotificationCopy.Preview(
                            title = pulseTitle,
                            subtitle = NotificationCopy.profileLine(content, pulseTitle),
                            body = tr("Pulse has something for you."),
                        )
                    } else {
                        val preview = NotificationCopy.preview(content)
                        val title = preview.title ?: alert.title ?: generic.title.orEmpty()
                        val body = preview.body ?: alert.body ?: generic.body.orEmpty()
                        NotificationCopy.Preview(
                            title = title,
                            subtitle = preview.subtitle,
                            body = body,
                        )
                    }
                }
            }
        }
    }
}

internal fun Context.notificationTapIntent(
    notificationId: Int,
    tap: PushTap?,
    notificationTag: String? = null,
): PendingIntent {
    val intent = Intent(this, app.conduit.android.MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        if (notificationTag != null) {
            action = "app.conduit.android.OUTBOX_TAP.$notificationTag"
            putExtra(PushNotifier.EXTRA_NOTIFICATION_TAG, notificationTag)
        }
        putExtra(PushNotifier.EXTRA_NOTIFICATION_ID, notificationId)
        tap?.let { putPushTapExtras(it) }
    }
    val requestCode = if (notificationTag != null) PushNotifier.outboxPendingRequestCode(notificationTag, 2) else notificationId
    return PendingIntent.getActivity(this, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
}

internal fun Intent.putPushTapExtras(tap: PushTap) {
    putExtra(PushNotifier.EXTRA_SESSION_ID, tap.sessionId)
    tap.profile?.let { putExtra(PushNotifier.EXTRA_PROFILE, it) }
    tap.type?.let { putExtra(PushNotifier.EXTRA_TYPE, it) }
    tap.durableSessionId?.let { putExtra(PushNotifier.EXTRA_DURABLE_SESSION_ID, it) }
    putExtra(PushNotifier.EXTRA_HAS_DECISION, tap.hasDecision)
    putExtra(PushNotifier.EXTRA_HAS_CALL, tap.hasCall)
    if (tap.alternateSessionIds.isNotEmpty()) {
        putStringArrayListExtra(PushNotifier.EXTRA_ALTERNATE_SESSION_IDS, ArrayList(tap.alternateSessionIds))
    }
    tap.workRef?.let { putExtra(PushNotifier.EXTRA_WORK_REF, it) }
    tap.roomId?.let { putExtra(PushNotifier.EXTRA_ROOM_ID, it) }
    tap.decision?.let { putExtra(PushNotifier.EXTRA_DECISION, it.toString()) }
    tap.command?.let { putExtra(PushNotifier.EXTRA_COMMAND, it) }
    tap.description?.let { putExtra(PushNotifier.EXTRA_DESCRIPTION, it) }
    tap.feedReport?.let {
        putExtra(PushNotifier.EXTRA_FEED_ID, it.feedId)
        putExtra(PushNotifier.EXTRA_REPORT_ID, it.reportId)
        putExtra(PushNotifier.EXTRA_TAP_DASHBOARD_ID, it.dashboardId)
    }
}

internal fun Intent.clearPushTapExtras() = listOf(
    PushNotifier.EXTRA_SESSION_ID, PushNotifier.EXTRA_PROFILE, PushNotifier.EXTRA_TYPE,
    PushNotifier.EXTRA_DURABLE_SESSION_ID, PushNotifier.EXTRA_HAS_DECISION, PushNotifier.EXTRA_HAS_CALL,
    PushNotifier.EXTRA_ALTERNATE_SESSION_IDS, PushNotifier.EXTRA_WORK_REF, PushNotifier.EXTRA_ROOM_ID,
    PushNotifier.EXTRA_DECISION, PushNotifier.EXTRA_COMMAND, PushNotifier.EXTRA_DESCRIPTION,
    PushNotifier.EXTRA_FEED_ID, PushNotifier.EXTRA_REPORT_ID, PushNotifier.EXTRA_TAP_DASHBOARD_ID,
).forEach(::removeExtra)
