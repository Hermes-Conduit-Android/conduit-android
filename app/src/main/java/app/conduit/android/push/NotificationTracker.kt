package app.conduit.android.push

internal fun String?.clean(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

internal fun Collection<String>.cleanSet(): Set<String> =
    mapNotNullTo(LinkedHashSet()) { it.clean() }

/**
 * Tracks active Conduit notifications so opening or acting on a thread clears
 * only the notifications it supersedes (iOS `ReadChatNotifications`), collapses
 * group-room completions to one per room (iOS `RoomHandoffs`), and computes the
 * app icon badge count for [NotificationBadgeMode] (iOS `AppIconBadge`).
 *
 * Pure Kotlin/JVM for direct unit testing.
 */
class NotificationTracker {

    /** Identifies an active notification in Android's shade (optional [tag] + [id]). */
    data class NotificationKey(val id: Int, val tag: String? = null)

    data class ActiveEntry(
        val notificationId: Int,
        val type: String?,
        val profile: String?,
        val sessionIds: Set<String> = emptySet(),
        val roomId: String? = null,
        val workRef: String? = null,
        val waitId: String? = null,
        val waitKind: String? = null,
        val dashboardId: String? = null,
        val tag: String? = null,
        val conversationKey: String? = null,
        val workRefs: Set<String> = emptySet(),
    ) {
        val key: NotificationKey get() = NotificationKey(notificationId, tag)

        val isWaiting: Boolean get() = type in WAITING_TYPES

        val allWorkRefs: Set<String>
            get() = (workRefs + listOfNotNull(workRef)).cleanSet()

        /** Unique chat/room/work key used for badge deduplication (order-independent). */
        val badgeKey: String
            get() {
                val dash = dashboardId.clean()?.lowercase()?.let { "$it:" }.orEmpty()
                conversationKey.clean()?.let { return "$dash$it" }
                return when {
                    !roomId.isNullOrBlank() -> "${dash}room:${roomId.trim()}"
                    sessionIds.isNotEmpty() -> "${dash}chat:${profile.orEmpty().lowercase()}:${sessionIds.min()}"
                    !workRef.isNullOrBlank() -> "${dash}work:${profile.orEmpty().lowercase()}:${workRef.trim().lowercase()}"
                    else -> "notif:$notificationId"
                }
            }

        fun matchesDashboard(targetDashboardId: String?): Boolean {
            val wanted = targetDashboardId.clean() ?: return true
            val own = dashboardId.clean() ?: return true
            return own.equals(wanted, ignoreCase = true)
        }

        fun matchesProfile(targetProfile: String?): Boolean {
            val wanted = targetProfile.clean() ?: return true
            val own = profile.clean() ?: return true
            return own.equals(wanted, ignoreCase = true)
        }

        fun matchesSessionsOrWork(
            wantedSessions: Set<String>,
            wantedWorkRef: String?,
            wantedConversationKey: String? = null,
        ): Boolean {
            val cleanConv = wantedConversationKey.clean()
            if (cleanConv != null && !isWaiting && conversationKey?.equals(cleanConv, ignoreCase = true) == true) {
                return true
            }
            if (wantedSessions.isNotEmpty() && sessionIds.any { it in wantedSessions }) return true
            val cleanWork = wantedWorkRef.clean() ?: return false
            return allWorkRefs.any { it.equals(cleanWork, ignoreCase = true) }
        }
    }

    private val lock = Any()
    private val active = LinkedHashMap<NotificationKey, ActiveEntry>()

    /** Records a normalized [ActiveEntry], optionally merging accumulated IDs/workRefs into an existing non-waiting entry. */
    fun record(entry: ActiveEntry, mergeExisting: Boolean = false): ActiveEntry = synchronized(lock) {
        val cleanWork = entry.workRef.clean()
        val cleanWorkRefs = (entry.workRefs + listOfNotNull(cleanWork)).cleanSet()
        val normalized = ActiveEntry(
            notificationId = entry.notificationId,
            type = entry.type.clean(),
            profile = entry.profile.clean(),
            sessionIds = entry.sessionIds.cleanSet(),
            roomId = entry.roomId.clean(),
            workRef = cleanWork ?: cleanWorkRefs.firstOrNull(),
            waitId = entry.waitId.clean(),
            waitKind = entry.waitKind.clean(),
            dashboardId = entry.dashboardId.clean(),
            tag = entry.tag.clean(),
            conversationKey = entry.conversationKey.clean(),
            workRefs = cleanWorkRefs,
        )
        val existing = if (mergeExisting) active[normalized.key]?.takeIf { !it.isWaiting && !normalized.isWaiting } else null
        val stored = existing?.let {
            normalized.copy(
                sessionIds = mergeRecent(it.sessionIds, normalized.sessionIds),
                workRefs = mergeRecent(it.allWorkRefs, normalized.allWorkRefs),
                workRef = normalized.workRef ?: it.workRef,
                conversationKey = normalized.conversationKey ?: it.conversationKey,
            )
        } ?: normalized
        active[stored.key] = stored
        trimLocked()
        stored
    }

    private fun mergeRecent(old: Set<String>, recent: Set<String>): Set<String> =
        (old - recent + recent).toList().takeLast(MAX_MERGED_IDS).toSet()

    /** Returns an existing active grouped chat key sharing any session ID for the same dashboard and profile. */
    fun findActiveChatKey(dashboardId: String?, profile: String?, sessionIds: Collection<String>): String? = synchronized(lock) {
        val clean = sessionIds.cleanSet().ifEmpty { return@synchronized null }
        active.values.firstOrNull {
            it.tag == null && it.roomId == null && it.type in CONVERSATION_GROUP_TYPES && it.conversationKey != null &&
                it.matchesDashboard(dashboardId) && it.matchesProfile(profile) && it.sessionIds.any { id -> id in clean }
        }?.conversationKey
    }

    /** Convenience overload for callers/tests passing individual fields. */
    fun record(
        notificationId: Int,
        type: String?,
        profile: String?,
        sessionIds: Collection<String>,
        roomId: String?,
        workRef: String? = null,
        waitId: String? = null,
        waitKind: String? = null,
        dashboardId: String? = null,
        tag: String? = null,
    ) = record(
        ActiveEntry(notificationId, type, profile, sessionIds.cleanSet(), roomId, workRef, waitId, waitKind, dashboardId, tag),
    )

    /** Reconciles tracked untagged IDs against the system shade and hydrates any surviving pre-restart entries. */
    fun reconcile(activeNotificationIds: Set<Int>, hydrated: Collection<ActiveEntry> = emptyList()) =
        reconcileKeys(activeNotificationIds.mapTo(HashSet()) { NotificationKey(it) }, hydrated)

    /** Reconciles tracked (id, tag) keys against the system shade and hydrates any surviving pre-restart entries. */
    fun reconcileKeys(activeKeys: Set<NotificationKey>, hydrated: Collection<ActiveEntry> = emptyList()) = synchronized(lock) {
        active.keys.retainAll(activeKeys)
        for (entry in hydrated) {
            val normalized = entry.copy(tag = entry.tag.clean())
            if (normalized.key in activeKeys && normalized.key !in active) {
                active[normalized.key] = normalized
            }
        }
        trimLocked()
    }

    /** Removes a cancelled/dismissed notification from tracking. */
    fun remove(notificationId: Int, tag: String? = null) = synchronized(lock) {
        active.remove(NotificationKey(notificationId, tag.clean()))
    }

    /** Removes and returns every tracked notification key matching [predicate]. */
    fun takeMatchingKeys(predicate: (ActiveEntry) -> Boolean): List<NotificationKey> = synchronized(lock) {
        val toCancel = active.values.filter(predicate).map { it.key }
        toCancel.forEach { active.remove(it) }
        toCancel
    }

    /** Removes and returns every tracked notification ID matching [predicate]. */
    fun takeMatching(predicate: (ActiveEntry) -> Boolean): List<Int> =
        takeMatchingKeys(predicate).map { it.id }

    /** Clears notifications for a chat/workstream, returning full (id, tag) keys; keeps waiting alerts unless [includeWaiting] is true. */
    fun takeForChatKeys(
        profile: String?,
        sessionIds: Collection<String>,
        workRef: String? = null,
        includeWaiting: Boolean = false,
        dashboardId: String? = null,
        conversationKey: String? = null,
    ): List<NotificationKey> {
        val wanted = sessionIds.cleanSet()
        val cleanWork = workRef.clean()
        val cleanConv = conversationKey.clean()
        if (wanted.isEmpty() && cleanWork == null && cleanConv == null) return emptyList()
        return takeMatchingKeys { entry ->
            entry.roomId == null &&
                (includeWaiting || !entry.isWaiting) &&
                entry.matchesDashboard(dashboardId) &&
                entry.matchesProfile(profile) &&
                entry.matchesSessionsOrWork(wanted, cleanWork, cleanConv)
        }
    }

    /** Clears notifications for a chat/workstream; keeps waiting alerts unless [includeWaiting] is true. */
    fun takeForChat(
        profile: String?,
        sessionIds: Collection<String>,
        workRef: String? = null,
        includeWaiting: Boolean = false,
        dashboardId: String? = null,
    ): List<Int> = takeForChatKeys(profile, sessionIds, workRef, includeWaiting, dashboardId).map { it.id }

    /** Compatibility alias for clearing non-waiting notifications when opening a chat. */
    fun takeClearableForChat(profile: String?, sessionIds: Collection<String>): List<Int> =
        takeForChat(profile, sessionIds, includeWaiting = false)

    /** Clears pending approval (and `approval.not_sent`) notifications once answered or settled. */
    fun takeApprovals(
        profile: String? = null,
        sessionIds: Collection<String> = emptyList(),
        workRef: String? = null,
        roomId: String? = null,
        requestId: String? = null,
        excludeWorkstreams: Boolean = false,
        dashboardId: String? = null,
    ): List<Int> {
        val wantedSessions = sessionIds.cleanSet()
        val cleanWork = workRef.clean()
        val cleanRoom = roomId.clean()
        val cleanReq = requestId.clean()
        if (wantedSessions.isEmpty() && cleanWork == null && cleanRoom == null && cleanReq == null) return emptyList()
        return takeMatching { entry ->
            if (entry.type != "approval.needed" && entry.type != TYPE_APPROVAL_NOT_SENT) return@takeMatching false
            if (!entry.matchesDashboard(dashboardId)) return@takeMatching false
            if (cleanRoom != null) {
                if (entry.roomId?.equals(cleanRoom, ignoreCase = true) != true) return@takeMatching false
                entry.type == TYPE_APPROVAL_NOT_SENT || cleanReq == null || entry.waitId == null || entry.waitId == cleanReq
            } else {
                if (entry.roomId != null || !entry.matchesProfile(profile)) return@takeMatching false
                if (excludeWorkstreams && entry.workRef != null) return@takeMatching false
                if (entry.type == TYPE_APPROVAL_NOT_SENT) return@takeMatching entry.matchesSessionsOrWork(wantedSessions, cleanWork)
                val hasScope = entry.sessionIds.isNotEmpty() || entry.workRef != null
                val scopeOk = if (wantedSessions.isNotEmpty() || cleanWork != null) {
                    !hasScope || entry.matchesSessionsOrWork(wantedSessions, cleanWork)
                } else {
                    true
                }
                if (cleanReq != null && entry.waitId != null) {
                    entry.waitId == cleanReq && scopeOk
                } else {
                    entry.matchesSessionsOrWork(wantedSessions, cleanWork)
                }
            }
        }
    }

    /**
     * Clears in-chat clarify `input.needed` notifications once answered, expired, or settled.
     * Never clears "Asked you" questions ([WAIT_KIND_ASKED]) or workstream waits ([WAIT_KIND_WORKSTREAM]).
     */
    fun takeClarifies(
        profile: String?,
        sessionIds: Collection<String>,
        requestId: String? = null,
        dashboardId: String? = null,
    ): List<Int> {
        val wantedSessions = sessionIds.cleanSet()
        val cleanReq = requestId.clean()
        if (wantedSessions.isEmpty() && cleanReq == null) return emptyList()
        return takeMatching { entry ->
            if (entry.roomId != null || entry.type != "input.needed") return@takeMatching false
            if (!entry.matchesDashboard(dashboardId) || !entry.matchesProfile(profile)) return@takeMatching false
            if (entry.waitKind == WAIT_KIND_ASKED || entry.waitKind == WAIT_KIND_WORKSTREAM) return@takeMatching false
            val sessionOk = wantedSessions.isEmpty() || entry.sessionIds.isEmpty() || entry.sessionIds.any { it in wantedSessions }
            if (cleanReq != null) {
                if (entry.waitId != null) {
                    entry.waitId == cleanReq && sessionOk
                } else {
                    wantedSessions.isNotEmpty() && entry.sessionIds.any { it in wantedSessions }
                }
            } else {
                // Passive resume check leaves untagged relay workstream waits untouched.
                (entry.waitKind != null || entry.workRef == null) &&
                    wantedSessions.isNotEmpty() && entry.sessionIds.any { it in wantedSessions }
            }
        }
    }

    /** Clears an "Asked you" coordination question notification once answered or dismissed. */
    fun takeQuestion(profile: String?, questionId: String, dashboardId: String? = null): List<Int> {
        val cleanId = questionId.clean() ?: return emptyList()
        return takeMatching {
            it.type == "input.needed" &&
                it.waitKind != WAIT_KIND_CLARIFY &&
                it.waitKind != WAIT_KIND_WORKSTREAM &&
                it.matchesDashboard(dashboardId) &&
                it.matchesProfile(profile) &&
                it.waitId == cleanId
        }
    }

    /** Clears notifications for workstream [workRef], returning full (id, tag) keys; optionally includes its standalone workstream wait. */
    fun takeForWorkstreamKeys(
        profile: String?,
        workRef: String,
        sessionIds: Collection<String> = emptyList(),
        includeWorkWait: Boolean = false,
        dashboardId: String? = null,
    ): List<NotificationKey> {
        val cleanWork = workRef.clean() ?: return emptyList()
        val wantedSessions = sessionIds.cleanSet()
        return takeMatchingKeys { entry ->
            if (entry.roomId != null || !entry.matchesDashboard(dashboardId)) return@takeMatchingKeys false
            if (!entry.matchesProfile(profile) || !entry.matchesSessionsOrWork(wantedSessions, cleanWork)) return@takeMatchingKeys false
            !entry.isWaiting || (
                includeWorkWait &&
                    entry.type == "input.needed" &&
                    (
                        entry.waitKind == WAIT_KIND_WORKSTREAM ||
                            (entry.waitKind == null && entry.workRef?.equals(cleanWork, ignoreCase = true) == true)
                        )
                )
        }
    }

    /** Clears notifications for workstream [workRef]; optionally includes its standalone workstream wait. */
    fun takeForWorkstream(
        profile: String?,
        workRef: String,
        sessionIds: Collection<String> = emptyList(),
        includeWorkWait: Boolean = false,
        dashboardId: String? = null,
    ): List<Int> = takeForWorkstreamKeys(profile, workRef, sessionIds, includeWorkWait, dashboardId).map { it.id }

    /** Clears notifications for group room [roomId]: non-waiting on open, invites-only on answer, all on disband. */
    fun takeForRoom(
        roomId: String,
        includeWaiting: Boolean = false,
        invitesOnly: Boolean = false,
        dashboardId: String? = null,
    ): List<Int> {
        val cleanRoom = roomId.clean() ?: return emptyList()
        return takeMatching { entry ->
            if (!entry.matchesDashboard(dashboardId)) return@takeMatching false
            if (entry.roomId?.equals(cleanRoom, ignoreCase = true) != true) return@takeMatching false
            when {
                invitesOnly -> entry.type == "room.invite"
                includeWaiting -> true
                else -> !entry.isWaiting
            }
        }
    }

    /** Clears Pulse notifications (`pulse.*`, quiet-retry, and Pulse home-chat replies) once Pulse is opened. */
    fun takeForPulse(
        homeChatId: String? = null,
        profile: String? = null,
        dashboardId: String? = null,
    ): List<Int> {
        val cleanHome = homeChatId.clean()
        return takeMatching { entry ->
            if (!entry.matchesDashboard(dashboardId)) return@takeMatching false
            NotificationActions.isPulseType(entry.type) ||
                entry.notificationId == NotificationActions.pulseQuietRetryId ||
                (cleanHome != null && entry.type == "response.ready" && entry.matchesProfile(profile) && cleanHome in entry.sessionIds)
        }
    }

    /** Computes the badge number for [mode] across all currently active notifications. */
    fun badgeCount(mode: NotificationBadgeMode): Int = synchronized(lock) {
        when (mode) {
            NotificationBadgeMode.Off -> 0
            NotificationBadgeMode.NeedsYou -> active.values
                .filter { it.type == "approval.needed" || it.type == "input.needed" }
                .map { it.badgeKey }.toSet().size
            NotificationBadgeMode.Chats -> active.values
                .map { it.badgeKey }.toSet().size
        }
    }

    /** Clears all tracked entries (e.g. on sign out or disable). */
    fun clear() = synchronized(lock) { active.clear() }

    private fun trimLocked() {
        while (active.size > MAX_TRACKED) {
            // Prefer evicting a settled entry: a dropped waiting notification can
            // never be cleared later, so it would linger in the shade. If every
            // entry is waiting, fall back to the oldest to keep the map bounded.
            val victim = active.entries.firstOrNull { !it.value.isWaiting } ?: active.entries.first()
            active.remove(victim.key)
        }
    }

    companion object {
        /** Above the 50 notifications Android shows per app, so nothing on screen goes untracked. */
        private const val MAX_TRACKED = 128
        /** Room for the ids of every message a conversation notification can hold, usually up to five each. */
        private const val MAX_MERGED_IDS = 128

        const val TYPE_APPROVAL_NOT_SENT = "approval.not_sent"
        const val TYPE_CALL_MISSED = "call.missed"
        const val TYPE_LEGACY_WAITING = "legacy.waiting"

        const val WAIT_KIND_APPROVAL = "approval"
        const val WAIT_KIND_CLARIFY = "clarify"
        const val WAIT_KIND_ASKED = "asked"
        const val WAIT_KIND_WORKSTREAM = "workstream"

        /** Types that remain in the shade even when their chat is opened, until answered. */
        val WAITING_TYPES = setOf("approval.needed", "input.needed", "call.requested", "phone.changes", TYPE_LEGACY_WAITING)

        /** Types that collapse to one notification per conversation (bot + workstreams, chat, or room). */
        val ROOM_COLLAPSE_TYPES = setOf("response.ready", "turn.failed", "background_task.finished")
        val CONVERSATION_GROUP_TYPES = ROOM_COLLAPSE_TYPES

        /** Canonical conversation key shared by a bot's main Bot Chat and all of its workstreams. */
        fun botConversationKey(profile: String?): String =
            "bot:${profile.clean()?.lowercase() ?: DirectHostPushWatcher.DEFAULT_PROFILE}"

        /** Resolves the dashboard-independent conversation key for a room, bot (+ workstreams), or regular chat. */
        fun conversationKeyFor(
            profile: String?,
            roomId: String?,
            sessionIds: Collection<String>,
            isBotConversation: Boolean,
        ): String? = when {
            roomId.clean() != null -> "room:${roomId.clean()!!.lowercase()}"
            isBotConversation -> botConversationKey(profile)
            else -> sessionIds.firstNotNullOfOrNull { it.clean() }?.let {
                "chat:${profile.clean()?.lowercase() ?: DirectHostPushWatcher.DEFAULT_PROFILE}:$it"
            }
        }

        /** Stable notification ID; collapses conversation alerts (bot + workstreams, chat, room) to one per conversation. */
        fun notificationIdFor(
            type: String?,
            collapseId: String?,
            threadId: String?,
            roomId: String?,
            conversationKey: String? = null,
            dashboardId: String? = null,
        ): Int {
            val cleanConv = conversationKey.clean()
            val cleanRoom = roomId.clean()
            val dash = dashboardId.clean()?.lowercase()?.let { "$it:" }.orEmpty()
            val key = when {
                cleanConv != null && type in CONVERSATION_GROUP_TYPES -> "$dash$cleanConv"
                cleanRoom != null && type in ROOM_COLLAPSE_TYPES -> "room:$cleanRoom"
                else -> collapseId ?: threadId ?: type ?: "conduit"
            }
            return key.hashCode() and 0x7fffffff
        }
    }
}
