package app.conduit.android.push

/**
 * Tracks active Conduit notifications so opening a chat clears its delivered
 * non-waiting notifications (iOS `ReadChatHint` / `ReadChatNotifications`),
 * collapses group-room completions to one notification per room (iOS
 * `RoomHandoffs`), and computes the app icon badge count for
 * [NotificationBadgeMode] (iOS `AppIconBadge`).
 *
 * Pure Kotlin/JVM for direct unit testing.
 */
class NotificationTracker {

    data class ActiveEntry(
        val notificationId: Int,
        val type: String?,
        val profile: String?,
        val sessionIds: Set<String>,
        val roomId: String?,
    ) {
        val isWaiting: Boolean
            get() = type in WAITING_TYPES

        /** Unique chat/room key used for badge deduplication (order-independent across live/stored IDs). */
        val badgeKey: String
            get() = when {
                !roomId.isNullOrBlank() -> "room:${roomId.trim()}"
                sessionIds.isNotEmpty() -> "chat:${profile.orEmpty().lowercase()}:${sessionIds.min()}"
                else -> "notif:$notificationId"
            }
    }

    private val lock = Any()
    private val active = LinkedHashMap<Int, ActiveEntry>()

    /** Records a newly posted notification so it can later be cleared or counted. */
    fun record(
        notificationId: Int,
        type: String?,
        profile: String?,
        sessionIds: Collection<String>,
        roomId: String?,
    ) = synchronized(lock) {
        val cleanSessions = sessionIds
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toCollection(LinkedHashSet())
        active[notificationId] = ActiveEntry(
            notificationId = notificationId,
            type = type?.trim()?.takeIf { it.isNotEmpty() },
            profile = profile?.trim()?.takeIf { it.isNotEmpty() },
            sessionIds = cleanSessions,
            roomId = roomId?.trim()?.takeIf { it.isNotEmpty() },
        )
        while (active.size > MAX_TRACKED) {
            // Prefer evicting a settled entry: a dropped waiting notification can
            // never be cleared later, so it would linger in the shade. If every
            // entry is waiting, fall back to the oldest to keep the map bounded.
            val victim = active.entries.firstOrNull { !it.value.isWaiting } ?: active.entries.first()
            active.remove(victim.key)
        }
    }

    /** Prunes any tracked entries no longer present in the system notification shade. */
    fun reconcile(activeNotificationIds: Set<Int>) = synchronized(lock) {
        active.keys.retainAll(activeNotificationIds)
    }

    /** Removes a cancelled/dismissed notification from tracking. */
    fun remove(notificationId: Int) = synchronized(lock) {
        active.remove(notificationId)
    }

    /**
     * Returns and removes notification IDs that should be cancelled when the
     * user opens/reads a chat with [sessionIds] in [profile].
     *
     * Waiting notifications (`approval.needed`, `input.needed`, `call.requested`,
     * `phone.changes`) stay active until answered (matching iOS `ReadChatNotifications`).
     */
    fun takeClearableForChat(profile: String?, sessionIds: Collection<String>): List<Int> = synchronized(lock) {
        val wanted = sessionIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return emptyList()
        val targetProfile = profile?.trim()?.takeIf { it.isNotEmpty() }
        val toCancel = active.values
            .filter { entry ->
                !entry.isWaiting &&
                    (targetProfile == null || entry.profile == null || entry.profile.equals(targetProfile, ignoreCase = true)) &&
                    entry.sessionIds.any { it in wanted }
            }
            .map { it.notificationId }
        toCancel.forEach { active.remove(it) }
        toCancel
    }

    /** Computes the badge number for [mode] across all currently active notifications. */
    fun badgeCount(mode: NotificationBadgeMode): Int = synchronized(lock) {
        when (mode) {
            NotificationBadgeMode.Off -> 0
            NotificationBadgeMode.NeedsYou -> active.values
                .filter { it.type == "approval.needed" || it.type == "input.needed" }
                .map { it.badgeKey }
                .toSet()
                .size
            NotificationBadgeMode.Chats -> active.values
                .map { it.badgeKey }
                .toSet()
                .size
        }
    }

    /** Clears all tracked entries (e.g. on sign out or disable). */
    fun clear() = synchronized(lock) {
        active.clear()
    }

    companion object {
        private const val MAX_TRACKED = 128

        /** Types that remain in the shade even when their chat is opened, until answered. */
        val WAITING_TYPES = setOf("approval.needed", "input.needed", "call.requested", "phone.changes")

        /** Types that collapse to a single notification per group room (iOS `RoomHandoffs`). */
        val ROOM_COLLAPSE_TYPES = setOf("response.ready", "turn.failed", "background_task.finished")

        /** Stable notification ID for a notification; collapses group-room completions to one per room. */
        fun notificationIdFor(
            type: String?,
            collapseId: String?,
            threadId: String?,
            roomId: String?,
        ): Int {
            val cleanRoom = roomId?.trim()?.takeIf { it.isNotEmpty() }
            val key = if (cleanRoom != null && type in ROOM_COLLAPSE_TYPES) {
                "room:$cleanRoom"
            } else {
                collapseId ?: threadId ?: type ?: "conduit"
            }
            return key.hashCode() and 0x7fffffff
        }
    }
}
