package app.conduit.android.push

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.conduit.android.proto.StreamEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** Metadata recovered from a system turn-progress notification after process death. */
data class AdoptedTurnNotification(
    val notificationId: Int,
    val turnKey: String?,
    val attributes: TurnProgressAttributes?,
    val state: TurnProgressState?,
    val postedAtMs: Long,
    val isOngoing: Boolean,
)

/** Abstraction over Android's NotificationManager so [LiveTurnController] is JVM-testable. */
interface LiveTurnNotifier {
    fun post(notificationId: Int, turnKey: String, attributes: TurnProgressAttributes, state: TurnProgressState)
    fun cancel(notificationId: Int)
    fun activeNotifications(): List<AdoptedTurnNotification> = emptyList()
}

/**
 * Manages live turn-progress notifications for turns sent from Conduit: buffers pre-accept
 * events, applies [LiveTurnProgressReducer], throttles updates via [LiveTurnUpdateThrottle],
 * reconciles turns against `session.active_list`, auto-clears finished turns after 5 minutes,
 * and adopts or cancels lingering notifications across process restarts.
 *
 * All [LiveTurnNotifier] I/O is dispatched off the calling thread onto a single serialized
 * worker on [ioDispatcher] so UI callers never block on Binder IPC or disk avatar loads.
 */
class LiveTurnController(
    private val scope: CoroutineScope,
    private val isEnabled: () -> Boolean,
    private val notifier: LiveTurnNotifier,
    private val requestActiveSessions: suspend (profile: String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineContext = Dispatchers.IO,
    private val isAppInForeground: () -> Boolean = { false },
) {
    private class TrackedTurn(
        val key: String,
        val notificationId: Int,
        var attributes: TurnProgressAttributes,
        var state: TurnProgressState,
        var seq: Long = 0L,
        var posted: Boolean = false,
        var heldJob: Job? = null,
        var expireJob: Job? = null,
    ) {
        val isRunning: Boolean get() = !state.phase.isFinished
        fun toPost(): PendingPost = PendingPost(this, ++seq, notificationId, key, attributes, state)
    }

    private data class PendingPost(
        val entry: TrackedTurn,
        val seq: Long,
        val notificationId: Int,
        val turnKey: String,
        val attributes: TurnProgressAttributes,
        val state: TurnProgressState,
    )

    private sealed interface NotifyOp {
        data object Adopt : NotifyOp
        data class Post(val p: PendingPost) : NotifyOp
        data class Cancel(val ids: List<Int>) : NotifyOp
        data class EndAllSweep(val ids: Set<Int>) : NotifyOp
    }

    private class EarlyBuffer(val sessionIds: Set<String>, val events: ArrayDeque<StreamEvent> = ArrayDeque())
    private class RecheckHandle(val dueAtMs: Long, val job: Job)

    private val lock = Any()
    private val turns = HashMap<String, TrackedTurn>()
    private val early = ArrayList<EarlyBuffer>()
    private val rechecks = HashMap<String, RecheckHandle>()
    private val pendingOps = ArrayDeque<NotifyOp>()
    private var drainJob: Job? = null
    private val throttle = LiveTurnUpdateThrottle()
    private val absences = LiveTurnProgressReducer.RegistryAbsences()
    private var adoptQueued = false
    private var adopted = false

    /** Adopts or cancels lingering turn-progress notifications left behind by a prior process. */
    fun adoptExisting() {
        synchronized(lock) {
            if (adoptQueued || adopted) return
            adoptQueued = true
            enqueueOpLocked(NotifyOp.Adopt)
        }
    }

    /** Buffers stream events arriving while `prompt.submit` is still in flight. */
    fun turnSubmitting(sessionIds: Set<String>) {
        val clean = sessionIds.cleanSet()
        synchronized(lock) {
            early.removeAll { it.sessionIds.any { id -> id in clean } }
            if (!isEnabled() || clean.isEmpty()) return
            while (early.size >= EARLY_CHAT_LIMIT) early.removeAt(0)
            early += EarlyBuffer(clean)
        }
    }

    /** Starts tracking an accepted turn and replays buffered events atomically from its [StreamEvent.MessageStart]. */
    fun turnStarted(
        sessionIds: Set<String>,
        primaryId: String,
        linkId: String? = null,
        title: String,
        profile: String?,
        profileName: String? = null,
        dashboardId: String? = null,
    ) {
        adoptExisting()
        val clean = (sessionIds + listOfNotNull(primaryId, linkId)).cleanSet()
        val now = clock()
        synchronized(lock) {
            val heldEvents = early.firstOrNull { buf -> buf.sessionIds.any { it in clean } }?.events?.toList().orEmpty()
            early.removeAll { buf -> buf.sessionIds.any { it in clean } }
            if (!isEnabled() || clean.isEmpty()) return
            val replayed = LiveTurnProgressReducer.newTurnEvents(heldEvents)
            val resolvedLink = linkId.clean() ?: primaryId.clean() ?: clean.first()
            val turnKey = turnKeyFor(resolvedLink, profile, dashboardId)
            val notificationId = notificationIdFor(turnKey)
            val foreground = isAppInForeground()
            val toCancel = matchingKeysLocked(clean, includeFinished = true)
                .mapNotNull { removeTurnLocked(it)?.takeIf { r -> if (foreground) r.posted else r.notificationId != notificationId }?.notificationId }
                .distinct()
            val attrs = TurnProgressAttributes(
                chatTitle = title.clean() ?: "Hermes",
                startedAtMs = now,
                linkSessionId = resolvedLink,
                sessionIds = clean,
                profile = profile.clean(),
                profileName = profileName.clean(),
                dashboardId = dashboardId.clean(),
            )
            val entry = TrackedTurn(turnKey, notificationId, attrs, TurnProgressState())
            for (event in replayed) {
                if (event is StreamEvent.TitleChanged) {
                    event.title.clean()?.let { entry.attributes = entry.attributes.copy(chatTitle = it) }
                    continue
                }
                if (event is StreamEvent.Busy || event is StreamEvent.Running) continue
                val next = LiveTurnProgressReducer.apply(event, entry.state, now) ?: continue
                entry.state = next
                if (next.phase.isFinished) break
            }
            if (toCancel.isNotEmpty()) enqueueOpLocked(NotifyOp.Cancel(toCancel))
            if (foreground && !entry.isRunning) return
            turns[turnKey] = entry
            if (entry.isRunning) {
                throttle.started(turnKey, entry.state, now)
                scheduleExpireLocked(entry, LiveTurnProgressReducer.STALE_AFTER_MS)
            } else {
                scheduleExpireLocked(entry, LiveTurnProgressReducer.DISMISS_AFTER_END_MS)
            }
            if (!foreground) postNowLocked(entry)
        }
    }

    /** Processes one [StreamEvent] for matching early buffers and running turns. */
    fun observe(event: StreamEvent, sessionIds: Set<String> = emptySet()) {
        val ids = (sessionIds + event.sessionId).cleanSet()
        if (ids.isEmpty()) return
        val now = clock()
        synchronized(lock) {
            early.firstOrNull { buf -> buf.sessionIds.any { it in ids } }?.let { buf ->
                if (buf.events.size >= EARLY_EVENT_LIMIT) buf.events.removeFirst()
                buf.events.addLast(event)
            }
            for (key in matchingKeysLocked(ids, includeFinished = false)) {
                val entry = turns[key] ?: continue
                if (event is StreamEvent.TitleChanged) {
                    event.title.clean()?.let { entry.attributes = entry.attributes.copy(chatTitle = it) }
                    continue
                }
                val isIdle = event is StreamEvent.Busy || event is StreamEvent.Running
                if (isIdle && now - entry.attributes.startedAtMs < LiveTurnProgressReducer.IDLE_SIGNAL_GRACE_MS) {
                    continue
                }
                val next = LiveTurnProgressReducer.apply(event, entry.state, now) ?: continue
                entry.state = next
                if (next.phase.isFinished) {
                    finishOrDropLocked(entry, next)
                } else {
                    absences.forget(key)
                    scheduleExpireLocked(entry, LiveTurnProgressReducer.STALE_AFTER_MS)
                    if (isAppInForeground()) {
                        entry.heldJob?.cancel()
                        entry.heldJob = null
                    } else when (val decision = throttle.offer(next, key, now)) {
                        LiveTurnUpdateThrottle.Decision.Now -> postNowLocked(entry)
                        is LiveTurnUpdateThrottle.Decision.At -> if (entry.heldJob == null) {
                            val waitMs = (decision.dueMs - now).coerceAtLeast(0L)
                            entry.heldJob = scope.launch { delay(waitMs); sendHeld(entry) }
                        }
                    }
                }
            }
        }
    }

    /** Flushes every throttled update immediately (called when the app moves to background). */
    fun flushHeld() = synchronized(lock) {
        if (!isAppInForeground()) publishRunningLocked(clock(), includeUnposted = false)
    }

    /** Hides ongoing turn notifications while Conduit is in front and publishes running turns on backgrounding. */
    fun onForegroundChanged(inForeground: Boolean) = synchronized(lock) {
        if (inForeground) {
            val toCancel = turns.values.filter { it.isRunning }.mapNotNull { entry ->
                entry.heldJob?.cancel()
                entry.heldJob = null
                throttle.forget(entry.key)
                if (!entry.posted) return@mapNotNull null
                entry.posted = false
                entry.seq += 1L
                entry.notificationId
            }
            if (toCancel.isNotEmpty()) enqueueOpLocked(NotifyOp.Cancel(toCancel))
        } else if (isEnabled() && !isAppInForeground()) {
            publishRunningLocked(clock(), includeUnposted = true)
        }
    }

    private fun publishRunningLocked(now: Long, includeUnposted: Boolean) {
        for (entry in turns.values) {
            if (!entry.isRunning) continue
            val held = throttle.holds(entry.key)
            if (!held && (!includeUnposted || entry.posted)) continue
            if (held) throttle.due(entry.key, now)?.let { entry.state = it }
            if (includeUnposted) throttle.started(entry.key, entry.state, now)
            postNowLocked(entry)
        }
    }

    private fun postNowLocked(entry: TrackedTurn) {
        entry.heldJob?.cancel()
        entry.heldJob = null
        entry.posted = true
        enqueueOpLocked(NotifyOp.Post(entry.toPost()))
    }

    /**
     * Reconciles running turns against a full `session.active_list` snapshot for [profile] on
     * [dashboardId]. Returns `true` when at least one turn was seen absent for the first time.
     */
    fun reconcile(
        liveSessionIds: Set<String>,
        profile: String,
        dashboardId: String?,
        nowMs: Long = clock(),
    ): Boolean {
        adoptExisting()
        var confirmationNeeded = false
        synchronized(lock) {
            var postGraceDelayMs: Long? = null
            val over = turns.values.filter { it.isRunning }.filter { entry ->
                val verdict = LiveTurnProgressReducer.registryVerdict(
                    entry.attributes, entry.state, liveSessionIds, profile, dashboardId, nowMs,
                )
                if (verdict == LiveTurnProgressReducer.RegistryVerdict.UNKNOWN &&
                    matchesScope(entry.attributes, profile, dashboardId) &&
                    entry.attributes.sessionIds.none { it in liveSessionIds }
                ) {
                    val wait = (LiveTurnProgressReducer.REGISTRY_GRACE_MS - (nowMs - entry.attributes.startedAtMs))
                        .coerceAtLeast(0L) + RECHECK_BUFFER_MS
                    postGraceDelayMs = postGraceDelayMs?.coerceAtMost(wait) ?: wait
                }
                when (absences.record(verdict, entry.key, nowMs)) {
                    LiveTurnProgressReducer.RegistryAbsences.Outcome.NONE -> false
                    LiveTurnProgressReducer.RegistryAbsences.Outcome.STARTED -> { confirmationNeeded = true; false }
                    LiveTurnProgressReducer.RegistryAbsences.Outcome.OVER -> true
                }
            }
            if (confirmationNeeded) {
                scheduleRecheckLocked(profile, LiveTurnProgressReducer.REGISTRY_ABSENCE_SPAN_MS + RECHECK_BUFFER_MS, nowMs)
            } else if (postGraceDelayMs != null) {
                scheduleRecheckLocked(profile, postGraceDelayMs, nowMs)
            }
            for (entry in over) {
                val done = LiveTurnProgressReducer.finished(entry.state, TurnPhase.DONE, nowMs = null)
                finishOrDropLocked(entry, done)
            }
        }
        return confirmationNeeded
    }

    fun activeProfiles(): Set<String> = synchronized(lock) {
        turns.values.filter { it.isRunning }.mapNotNull { it.attributes.profile }.toSet()
    }

    fun recheckActiveProfiles() {
        adoptExisting()
        for (profile in activeProfiles()) {
            scope.launch { runCatching { requestActiveSessions(profile) } }
        }
    }

    /** Cancels turns belonging to [dashboardId] as well as any untagged (`dashboardId == null`) turns. */
    fun endTurns(dashboardId: String?) {
        adoptExisting()
        synchronized(lock) {
            val toCancel = turns.values
                .filter { it.attributes.dashboardId == null || it.attributes.dashboardId == dashboardId }
                .map { it.key }
                .mapNotNull { removeTurnLocked(it)?.notificationId }
            if (toCancel.isNotEmpty()) enqueueOpLocked(NotifyOp.Cancel(toCancel))
        }
    }

    /** Cancels every active, finished, and lingering turn-progress notification. */
    fun endAll() {
        synchronized(lock) {
            adoptQueued = true
            adopted = true
            pendingOps.removeAll { it is NotifyOp.Adopt }
            early.clear()
            rechecks.values.forEach { it.job.cancel() }
            rechecks.clear()
            val trackedIds = turns.keys.toList().mapNotNull { removeTurnLocked(it)?.notificationId }.toSet()
            enqueueOpLocked(NotifyOp.EndAllSweep(trackedIds))
        }
    }

    fun clearFinishedForChat(sessionIds: Collection<String>) = clearMatching(sessionIds, includeRunning = false)

    fun clearForChat(sessionIds: Collection<String>) = clearMatching(sessionIds, includeRunning = true)

    fun onNotificationTapped(notificationId: Int) {
        synchronized(lock) {
            turns.values.firstOrNull { !it.isRunning && it.notificationId == notificationId }?.let { removeTurnLocked(it.key) }
        }
    }

    private fun clearMatching(sessionIds: Collection<String>, includeRunning: Boolean) {
        val clean = sessionIds.cleanSet()
        if (clean.isEmpty()) return
        synchronized(lock) {
            if (includeRunning) early.removeAll { buf -> buf.sessionIds.any { it in clean } }
            val toCancel = turns.values
                .filter { (includeRunning || !it.isRunning) && it.attributes.sessionIds.any { id -> id in clean } }
                .map { it.key }
                .mapNotNull { removeTurnLocked(it)?.notificationId }
            if (toCancel.isNotEmpty()) enqueueOpLocked(NotifyOp.Cancel(toCancel))
        }
    }

    private suspend fun sendHeld(entry: TrackedTurn) {
        val self = coroutineContext[Job]
        synchronized(lock) {
            if (turns[entry.key] !== entry || !entry.isRunning || entry.heldJob !== self) return
            entry.heldJob = null
            if (isAppInForeground()) return
            entry.state = throttle.due(entry.key, clock()) ?: return
            postNowLocked(entry)
        }
    }

    private fun finishOrDropLocked(entry: TrackedTurn, finalState: TurnProgressState) {
        if (!isAppInForeground()) {
            entry.posted = true
            enqueueOpLocked(NotifyOp.Post(finishLocked(entry, finalState)))
            return
        }
        if (removeTurnLocked(entry.key)?.posted == true) enqueueOpLocked(NotifyOp.Cancel(listOf(entry.notificationId)))
    }

    private fun finishLocked(entry: TrackedTurn, finalState: TurnProgressState): PendingPost {
        absences.forget(entry.key)
        throttle.forget(entry.key)
        entry.heldJob?.cancel()
        entry.heldJob = null
        entry.state = finalState
        scheduleExpireLocked(entry, LiveTurnProgressReducer.DISMISS_AFTER_END_MS)
        return entry.toPost()
    }

    private fun scheduleExpireLocked(entry: TrackedTurn, delayMs: Long) {
        entry.expireJob?.cancel()
        entry.expireJob = scope.launch {
            delay(delayMs.coerceAtLeast(0L))
            val self = coroutineContext[Job]
            synchronized(lock) {
                if (turns[entry.key] !== entry || entry.expireJob !== self) return@launch
                removeTurnLocked(entry.key)?.takeIf { it.posted }?.notificationId?.let {
                    enqueueOpLocked(NotifyOp.Cancel(listOf(it)))
                }
            }
        }
    }

    private fun scheduleRecheckLocked(profile: String, delayMs: Long, nowMs: Long) {
        val normalized = profile.trim().lowercase()
        if (normalized.isEmpty()) return
        val dueAt = nowMs + delayMs
        val existing = rechecks[normalized]
        if (existing != null && existing.job.isActive && existing.dueAtMs <= dueAt) return
        existing?.job?.cancel()
        var handle: RecheckHandle? = null
        val job = scope.launch {
            delay(delayMs.coerceAtLeast(0L))
            synchronized(lock) { if (rechecks[normalized] === handle) rechecks.remove(normalized) }
            runCatching { requestActiveSessions(profile) }
        }
        handle = RecheckHandle(dueAt, job)
        rechecks[normalized] = handle
    }

    private fun enqueueOpLocked(op: NotifyOp) {
        pendingOps.addLast(op)
        if (drainJob?.isActive != true) {
            drainJob = scope.launch(ioDispatcher) { drainNotifyOps() }
        }
    }

    private fun drainNotifyOps() {
        while (true) {
            val op = synchronized(lock) {
                if (pendingOps.isEmpty()) {
                    drainJob = null
                    return
                }
                pendingOps.removeFirst()
            }
            when (op) {
                NotifyOp.Adopt -> runAdoptOnIo()
                is NotifyOp.Post -> {
                    val current = synchronized(lock) {
                        turns[op.p.turnKey]?.let { it === op.p.entry && it.seq == op.p.seq } == true
                    }
                    if (current) notifier.post(op.p.notificationId, op.p.turnKey, op.p.attributes, op.p.state)
                }
                is NotifyOp.Cancel -> op.ids.forEach(notifier::cancel)
                is NotifyOp.EndAllSweep -> {
                    val allIds = LinkedHashSet(op.ids)
                    notifier.activeNotifications().forEach { allIds += it.notificationId }
                    val liveIds = synchronized(lock) { turns.values.map { it.notificationId }.toSet() }
                    (allIds - liveIds).forEach(notifier::cancel)
                }
            }
        }
    }

    private fun runAdoptOnIo() {
        val systemItems = notifier.activeNotifications()
        val now = clock()
        val toCancel = synchronized(lock) {
            if (adopted) return
            adopted = true
            val enabled = isEnabled()
            buildList {
                for (item in systemItems) {
                    val attrs = item.attributes
                    val state = item.state
                    val key = item.turnKey
                    if (!enabled || attrs == null || state == null || key.isNullOrEmpty()) {
                        if (!enabled || item.isOngoing || now - item.postedAtMs >= LiveTurnProgressReducer.DISMISS_AFTER_END_MS) {
                            add(item.notificationId)
                        }
                        continue
                    }
                    val remaining = if (state.phase.isFinished) {
                        (LiveTurnProgressReducer.DISMISS_AFTER_END_MS - (now - (state.endedAtMs ?: item.postedAtMs)))
                            .coerceAtMost(LiveTurnProgressReducer.DISMISS_AFTER_END_MS)
                    } else {
                        (LiveTurnProgressReducer.STALE_AFTER_MS - (now - attrs.startedAtMs))
                            .coerceAtMost(LiveTurnProgressReducer.STALE_AFTER_MS)
                    }
                    if (remaining <= 0L) {
                        add(item.notificationId)
                    } else if (key !in turns) {
                        val hideOngoing = !state.phase.isFinished && isAppInForeground()
                        val entry = TrackedTurn(key, item.notificationId, attrs, state, posted = !hideOngoing)
                        turns[key] = entry
                        if (entry.isRunning) throttle.started(key, state, now)
                        scheduleExpireLocked(entry, remaining)
                        if (hideOngoing) add(item.notificationId)
                    }
                }
            }
        }
        toCancel.forEach(notifier::cancel)
    }

    private fun matchesScope(attributes: TurnProgressAttributes, profile: String, dashboardId: String?): Boolean =
        (attributes.dashboardId == null || attributes.dashboardId == dashboardId) &&
            (attributes.profile == null || attributes.profile.trim().equals(profile.trim(), ignoreCase = true))

    private fun matchingKeysLocked(ids: Set<String>, includeFinished: Boolean): List<String> =
        turns.values.filter { (includeFinished || it.isRunning) && it.attributes.sessionIds.any { id -> id in ids } }.map { it.key }

    private fun removeTurnLocked(key: String): TrackedTurn? {
        absences.forget(key)
        throttle.forget(key)
        return turns.remove(key)?.also {
            it.heldJob?.cancel()
            it.expireJob?.cancel()
        }
    }

    companion object {
        const val TURN_PROGRESS_ID_BASE = 46_000
        private const val EARLY_CHAT_LIMIT = 4
        private const val EARLY_EVENT_LIMIT = 64
        private const val RECHECK_BUFFER_MS = 1_000L

        fun turnKeyFor(linkSessionId: String, profile: String?, dashboardId: String?): String =
            listOf(dashboardId.orEmpty().trim(), profile.orEmpty().trim().lowercase(), linkSessionId.trim()).joinToString("|")

        fun notificationIdFor(turnKey: String): Int =
            TURN_PROGRESS_ID_BASE + (turnKey.hashCode() and 0x0FFF)
    }
}

/** Android `NotificationCompat` implementation of [LiveTurnNotifier] on [PushNotifier.CHANNEL_TURN_PROGRESS]. */
class AndroidLiveTurnNotifier(
    private val context: Context,
    private val store: PushStore,
    private val ensureChannels: () -> Unit,
    private val avatarCache: NotificationAvatarCache? = null,
    private val dashboardScopeProvider: () -> String = { "" },
) : LiveTurnNotifier {

    @Volatile private var channelsEnsured = false

    override fun post(
        notificationId: Int,
        turnKey: String,
        attributes: TurnProgressAttributes,
        state: TurnProgressState,
    ) {
        if (!channelsEnsured) {
            ensureChannels()
            channelsEnsured = true
        }
        try {
            NotificationManagerCompat.from(context).notify(
                notificationId,
                buildNotification(notificationId, turnKey, attributes, state),
            )
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS wasn't granted.
        }
    }

    override fun cancel(notificationId: Int) = NotificationManagerCompat.from(context).cancel(notificationId)

    override fun activeNotifications(): List<AdoptedTurnNotification> {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return emptyList()
        val active = runCatching { manager.activeNotifications }.getOrNull() ?: return emptyList()
        return active.filter { it.notification?.channelId == PushNotifier.CHANNEL_TURN_PROGRESS }.map { sbn ->
            val parsed = parseExtras(sbn.notification.extras)
            AdoptedTurnNotification(
                notificationId = sbn.id,
                turnKey = parsed?.first,
                attributes = parsed?.second,
                state = parsed?.third,
                postedAtMs = sbn.postTime,
                isOngoing = (sbn.notification.flags and Notification.FLAG_ONGOING_EVENT) != 0,
            )
        }
    }

    internal fun buildNotification(
        notificationId: Int,
        turnKey: String,
        attributes: TurnProgressAttributes,
        state: TurnProgressState,
    ): Notification {
        val detail = store.notificationDetail
        val publicVersion = buildCoreNotification(
            notificationId = notificationId,
            turnKey = turnKey,
            attributes = attributes,
            state = state,
            detail = NotificationDetail.Generic,
            includeExtras = false,
        ).build()
        return buildCoreNotification(
            notificationId = notificationId,
            turnKey = turnKey,
            attributes = attributes,
            state = state,
            detail = detail,
            includeExtras = true,
        )
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .build()
    }

    private fun buildCoreNotification(
        notificationId: Int,
        turnKey: String,
        attributes: TurnProgressAttributes,
        state: TurnProgressState,
        detail: NotificationDetail,
        includeExtras: Boolean,
    ): NotificationCompat.Builder {
        val rendered = LiveTurnCopy.format(attributes, state, detail)
        val tap = PushTap(
            sessionId = attributes.linkSessionId,
            profile = attributes.profile,
            durableSessionId = attributes.linkSessionId,
            alternateSessionIds = TapChat.sanitizeAlternates(attributes.linkSessionId, attributes.sessionIds),
        )
        val pendingIntent = context.notificationTapIntent(notificationId, tap)
        val builder = NotificationCompat.Builder(context, PushNotifier.CHANNEL_TURN_PROGRESS)
            .setSmallIcon(app.conduit.android.R.drawable.ic_stat_conduit)
            .setContentTitle(rendered.title)
            .setSubText(rendered.subText)
            .setContentIntent(pendingIntent)
            .setOngoing(rendered.ongoing)
            .setAutoCancel(!rendered.ongoing)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setUsesChronometer(rendered.showChronometer)
            .setProgress(if (rendered.progressPercent != null) 100 else 0, rendered.progressPercent ?: 0, rendered.indeterminate)
        if (includeExtras) {
            builder.addExtras(buildExtras(turnKey, attributes, state, redactDetails = detail == NotificationDetail.Generic))
        }
        rendered.text?.let(builder::setContentText)
        if (detail != NotificationDetail.Generic) {
            avatarCache?.get(attributes.profile, scope = dashboardScopeProvider())?.let(builder::setLargeIcon)
        }
        val whenMs = if (rendered.showChronometer) attributes.startedAtMs else state.endedAtMs
        builder.setShowWhen(whenMs != null)
        whenMs?.let(builder::setWhen)
        rendered.actionLabel?.let { label ->
            builder.addAction(app.conduit.android.R.drawable.ic_stat_conduit, label, pendingIntent)
        }
        return builder
    }

    companion object {
        internal const val EXTRA_TURN_STATE = "app.conduit.android.push.turn_state"

        internal fun buildExtras(
            turnKey: String,
            attributes: TurnProgressAttributes,
            state: TurnProgressState,
            redactDetails: Boolean = false,
        ): Bundle = Bundle().apply {
            val json = buildJsonObject {
                put("key", turnKey)
                put("started_at", attributes.startedAtMs)
                put("link_id", attributes.linkSessionId)
                put("session_ids", buildJsonArray { attributes.sessionIds.forEach { add(JsonPrimitive(it)) } })
                attributes.profile?.let { put("profile", it) }
                if (!redactDetails) {
                    attributes.profileName?.let { put("profile_name", it) }
                    put("chat_title", attributes.chatTitle)
                }
                attributes.dashboardId?.let { put("dashboard_id", it) }
                put("phase", state.phase.raw)
                state.tool?.let { put("tool", it.raw) }
                put("tools", state.tools)
                state.contextPercent?.let { put("context", it) }
                state.endedAtMs?.let { put("ended_at", it) }
            }
            putString(EXTRA_TURN_STATE, json.toString())
        }

        internal fun parseExtras(extras: Bundle?): Triple<String, TurnProgressAttributes, TurnProgressState>? {
            val raw = extras?.getString(EXTRA_TURN_STATE) ?: return null
            val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
            fun str(k: String) = (obj[k] as? JsonPrimitive)?.contentOrNull.clean()
            val key = str("key") ?: return null
            val linkId = str("link_id") ?: return null
            val startedAt = (obj["started_at"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L } ?: return null
            val sessionIds = (obj["session_ids"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .cleanSet().ifEmpty { setOf(linkId) }
            val attrs = TurnProgressAttributes(
                chatTitle = str("chat_title") ?: "Hermes",
                startedAtMs = startedAt,
                linkSessionId = linkId,
                sessionIds = sessionIds,
                profile = str("profile"),
                profileName = str("profile_name"),
                dashboardId = str("dashboard_id"),
            )
            val state = TurnProgressState(
                phase = TurnPhase.fromRaw(str("phase")),
                tool = ToolCategory.fromRaw(str("tool")),
                tools = ((obj["tools"] as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0),
                contextPercent = (obj["context"] as? JsonPrimitive)?.intOrNull?.takeIf { it in 0..100 },
                endedAtMs = (obj["ended_at"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L },
            )
            return Triple(key, attrs, state)
        }
    }
}
