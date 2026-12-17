package app.conduit.android.push

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import app.conduit.android.data.tr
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
    /** A call from Hermes this phone answered: open the chat's voice conversation too (iOS' answer opens voice). */
    val startVoice: Boolean = false,
    /** That call's notification id, the connection to end when its voice screen closes; null without one. */
    val callId: Int? = null,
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
) {
    /**
     * Whether this tap could be a Pulse reply push (iOS `opensPulseScreen`,
     * PulseFeed.swift): a plain reply tap — no Reply words, no decision, no
     * call. The caller still checks the tap's chat is Pulse's home chat.
     */
    val mightOpenPulseScreen: Boolean
        get() = type == "response.ready" && reply == null && !startVoice && !hasDecision && !hasCall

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
    private val _pending = MutableStateFlow<Map<String, String>>(emptyMap())

    /** The words still waiting, by chat (its stored id). */
    val pending: StateFlow<Map<String, String>> = _pending.asStateFlow()

    fun put(sessionId: String, text: String) {
        if (sessionId.isBlank() || text.isBlank()) return
        synchronized(lock) { _pending.value = _pending.value + (sessionId to text) }
    }

    /** Takes the words held for [sessionId], or null when there are none. */
    fun take(sessionId: String): String? = synchronized(lock) {
        val text = _pending.value[sessionId] ?: return null
        _pending.value = _pending.value - sessionId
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

/**
 * The chat on screen, so a push about it never interrupts the person already
 * reading it (iOS keeps every remote push quiet while Conduit is in front,
 * `ConduitApp.swift:294-380`).
 */
object VisibleChat {
    private data class Shown(val live: String?, val stored: String?, val profile: String?)

    @Volatile
    private var shown: Shown? = null

    fun show(live: String?, stored: String?, profile: String?) {
        shown = Shown(live?.takeIf { it.isNotBlank() }, stored?.takeIf { it.isNotBlank() }, profile)
    }

    fun clear() {
        shown = null
    }

    /** Whether a push that names this chat and profile is about the one on screen. */
    fun matches(
        sessionId: String?,
        storedSessionId: String?,
        profile: String?,
        alternateSessionIds: List<String> = emptyList(),
    ): Boolean {
        val onScreen = shown ?: return false
        if (profile != null && onScreen.profile != null && profile != onScreen.profile) return false
        return (listOfNotNull(sessionId, storedSessionId) + alternateSessionIds)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .any { it == onScreen.live || it == onScreen.stored }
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
) {
    private val pollMemory: DirectPollMemory = sharedPollMemory ?: DirectPollMemory(store)

    /** Tracks active notifications for read-clearing, room collapse, and badge counts. */
    val tracker = NotificationTracker()

    /** Rings the phone for a verified call from Hermes (Settings > Calls from Hermes). */
    private val incomingCalls by lazy { app.conduit.android.calls.IncomingCalls(context) }

    /**
     * Clears delivered non-waiting notifications for [sessionIds] in [profile]
     * when the chat opens, reconciling both in-memory tracking and live system
     * notifications (so pre-process-death notifications are cleared too).
     */
    fun clearForChat(profile: String?, sessionIds: Collection<String>) {
        val wanted = sessionIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val activeSbns = runCatching { manager?.activeNotifications }.getOrNull().orEmpty()
        if (manager != null) {
            tracker.reconcile(activeSbns.map { it.id }.toSet())
        }
        val toCancel = LinkedHashSet<Int>()
        toCancel += tracker.takeClearableForChat(profile, wanted)
        val targetProfile = profile?.trim()?.takeIf { it.isNotEmpty() }
        for (sbn in activeSbns) {
            val extras = sbn.notification?.extras ?: continue
            if (extras.getBoolean(EXTRA_TRACK_WAITING, false)) continue
            val sbnSessions = extras.getStringArrayList(EXTRA_TRACK_SESSION_IDS) ?: continue
            val sbnProfile = extras.getString(EXTRA_TRACK_PROFILE)?.trim()?.takeIf { it.isNotEmpty() }
            if (targetProfile != null && sbnProfile != null && !sbnProfile.equals(targetProfile, ignoreCase = true)) {
                continue
            }
            if (sbnSessions.any { it in wanted }) {
                toCancel += sbn.id
            }
        }
        val compat = NotificationManagerCompat.from(context)
        for (id in toCancel) {
            compat.cancel(id)
            tracker.remove(id)
        }
    }

    private fun reconcileTracker() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val activeIds = runCatching { manager.activeNotifications.map { it.id }.toSet() }.getOrNull() ?: return
        tracker.reconcile(activeIds)
    }

    private fun claimCallRing(ring: app.conduit.android.calls.IncomingCalls.Ring): Boolean {
        val callId = ring.call.id
        return callId.isEmpty() || pollMemory.claim(DirectHostPushWatcher.callRingClaimKey(callId))
    }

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
        val routing = buildJsonObject {
            put("type", alert.type)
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
            alert.command?.let { put("command", it) }
            alert.body?.let { put("summary", it) }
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
        )
    }

    /** Posts a silent retry notification when Pulse "Quiet for today" failed offline. */
    fun postPulseQuietRetry() {
        postSimpleNotification(
            notificationId = NotificationActions.pulseQuietRetryId,
            channel = CHANNEL_PASSIVE,
            title = tr("Couldn't quiet Pulse"),
            body = tr("Tap to open Pulse and try again."),
            tap = PushTap(sessionId = NotificationActions.SURFACE_SESSION_ID, profile = null, type = "pulse.noticed"),
            bigText = false,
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

    /** The notification saying an answer from a notification didn't go (one per chat). */
    fun postApprovalNotSent(copy: NotificationActions.NotSent, tap: PushTap?, sessionId: String?) {
        postSimpleNotification(
            notificationId = NotificationActions.notSentId(sessionId ?: tap?.sessionId),
            channel = CHANNEL_APPROVALS,
            title = copy.title,
            body = copy.body,
            tap = tap,
            bigText = true,
        )
    }

    private fun postSimpleNotification(
        notificationId: Int,
        channel: String,
        title: String,
        body: String,
        tap: PushTap?,
        bigText: Boolean,
    ): Boolean {
        ensureChannels()
        val intent = Intent(context, app.conduit.android.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_NOTIFICATION_ID, notificationId)
            tap?.let { putPushTap(it) }
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(app.conduit.android.R.drawable.ic_stat_conduit)
            .setLargeIcon(largeIcon)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setWhen(System.currentTimeMillis())
        if (bigText) {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
        }
        return try {
            NotificationManagerCompat.from(context).notify(notificationId, builder.build())
            true
        } catch (_: SecurityException) {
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
    ) {
        val routingSessionIds = (routing?.get("session_ids") as? JsonArray).orEmpty()
            .mapNotNull {
                (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull?.trim()?.takeIf { id -> id.isNotEmpty() }
            }
        val sessionId = routing?.string("session_id")
        val storedSessionId = routing?.string("stored_session_id")
        val profile = routing?.string("profile")
        val roomId = NotificationActions.roomId(routing) ?: routing?.string("room")
        if (routing != null && VisibleChat.matches(
                sessionId = sessionId,
                storedSessionId = storedSessionId,
                profile = profile,
                alternateSessionIds = routingSessionIds,
            )
        ) {
            return
        }
        val tap = routing?.let { routed -> NotificationActions.routingTap(routed) }
        val notificationId = NotificationTracker.notificationIdFor(
            type = type,
            collapseId = collapseId,
            threadId = threadId,
            roomId = roomId,
        )
        val channel = channelFor(type, level)
        ensureChannels()

        reconcileTracker()
        val trackedSessions = buildList {
            sessionId?.let(::add)
            storedSessionId?.let(::add)
            addAll(routingSessionIds)
        }.distinct()
        tracker.record(
            notificationId = notificationId,
            type = type,
            profile = profile,
            sessionIds = trackedSessions,
            roomId = roomId,
        )
        val badgeCount = tracker.badgeCount(store.badgeMode)
        val senderIcon = avatarCache?.get(profile, scope = dashboardScopeProvider()) ?: largeIcon

        val intent = Intent(context, app.conduit.android.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_NOTIFICATION_ID, notificationId)
            tap?.let { putPushTap(it) }
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val trackingExtras = Bundle().apply {
            putBoolean(EXTRA_TRACK_WAITING, type in NotificationTracker.WAITING_TYPES)
            profile?.let { putString(EXTRA_TRACK_PROFILE, it) }
            if (trackedSessions.isNotEmpty()) {
                putStringArrayList(EXTRA_TRACK_SESSION_IDS, ArrayList(trackedSessions))
            }
        }
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(app.conduit.android.R.drawable.ic_stat_conduit)
            .setLargeIcon(senderIcon)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .addExtras(trackingExtras)
            .setWhen(System.currentTimeMillis())
        if (badgeCount > 0) {
            builder.setNumber(badgeCount)
        }
        subtitle?.takeIf { it.isNotBlank() }?.let { builder.setSubText(it) }
        threadId?.let { builder.setGroup(it) }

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
                    builder.addAction(buildReplyAction(notificationId, fillExtras))
                }
            }
            NotificationActions.pulseCategory -> {
                builder.addAction(pulseQuietAction(notificationId, actionDashboardId))
            }
        }
        try {
            NotificationManagerCompat.from(context).notify(notificationId, builder.build())
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS wasn't granted.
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
        alert.roomApprovalRunId?.let { putExtra(ApprovalActionReceiver.EXTRA_ROOM_RUN_ID, it) }
        alert.roomApprovalRequestId?.let { putExtra(ApprovalActionReceiver.EXTRA_ROOM_REQUEST_ID, it) }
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
        fillExtras: Intent.() -> Unit,
    ): NotificationCompat.Action {
        val intent = Intent(context, ReplyActivity::class.java).apply {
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
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }

    private fun Intent.putPushTap(tap: PushTap) {
        putExtra(EXTRA_SESSION_ID, tap.sessionId)
        tap.profile?.let { putExtra(EXTRA_PROFILE, it) }
        tap.type?.let { putExtra(EXTRA_TYPE, it) }
        tap.durableSessionId?.let { putExtra(EXTRA_DURABLE_SESSION_ID, it) }
        putExtra(EXTRA_HAS_DECISION, tap.hasDecision)
        putExtra(EXTRA_HAS_CALL, tap.hasCall)
        if (tap.alternateSessionIds.isNotEmpty()) {
            putStringArrayListExtra(EXTRA_ALTERNATE_SESSION_IDS, ArrayList(tap.alternateSessionIds))
        }
        tap.workRef?.let { putExtra(EXTRA_WORK_REF, it) }
        tap.roomId?.let { putExtra(EXTRA_ROOM_ID, it) }
        tap.decision?.let { putExtra(EXTRA_DECISION, it.toString()) }
        tap.command?.let { putExtra(EXTRA_COMMAND, it) }
        tap.description?.let { putExtra(EXTRA_DESCRIPTION, it) }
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
        const val EXTRA_PAYLOAD = "app.conduit.android.push.payload"
        const val EXTRA_NOTIFICATION_ID = "app.conduit.android.push.notification_id"

        private const val EXTRA_TRACK_SESSION_IDS = "app.conduit.android.push.track_session_ids"
        private const val EXTRA_TRACK_PROFILE = "app.conduit.android.push.track_profile"
        private const val EXTRA_TRACK_WAITING = "app.conduit.android.push.track_waiting"

        private const val CHANNEL_APPROVALS = "approvals"
        private const val CHANNEL_REPLIES = "replies"
        private const val CHANNEL_PASSIVE = "passive"
        private const val LOCAL_TEST_NOTIFICATION_ID = 42199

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
