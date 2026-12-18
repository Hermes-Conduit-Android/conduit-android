package app.conduit.android.launch

/** A queued voice launch and its target workspace (iOS `PendingVoiceIntent`). */
data class PendingVoiceRequest(
    val profile: String?,
    val dashboardId: String?,
    val expiresAtMs: Long,
    val sessionId: String? = null,
) {
    /** Fresh strictly before [expiresAtMs] (matches iOS `now >= deadline` expiry). */
    fun isFresh(nowMs: Long): Boolean = nowMs < expiresAtMs

    /** Matches when each target id is absent or equals the opening chat's id. */
    fun matchesWorkspace(profile: String? = null, dashboardId: String? = null): Boolean =
        (this.profile == null || profile == null || this.profile == profile.trim()) &&
            (this.dashboardId == null || dashboardId == null || this.dashboardId == dashboardId.trim())

    /** Matches when workspace and optional destination [sessionId] match. */
    fun matches(profile: String? = null, dashboardId: String? = null, sessionId: String? = null): Boolean =
        matchesWorkspace(profile, dashboardId) &&
            (this.sessionId == null || this.sessionId == sessionId?.trim()?.ifEmpty { null })

    /** Matches when workspace matches and this request is untargeted or bound to one of [sessionIds]. */
    fun matchesAny(profile: String? = null, dashboardId: String? = null, sessionIds: Collection<String>): Boolean =
        matchesWorkspace(profile, dashboardId) &&
            (this.sessionId == null || sessionIds.any { this.sessionId == it.trim().ifEmpty { null } })
}

/**
 * One-slot mailbox for a pending voice launch (iOS `PendingVoiceIntentStore` /
 * `PendingVoiceLaunchPolicy.externalLaunchBudget`). The newest request wins,
 * taking clears it (except when a request bound to a different `sessionId` stays
 * waiting for its destination chat), and expired requests are dropped instead of
 * firing later.
 */
class PendingVoiceLaunch(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val ttlMs: Long = DEFAULT_TTL_MS,
) {
    private var pending: PendingVoiceRequest? = null

    @Synchronized
    fun request(
        profile: String? = null,
        dashboardId: String? = null,
        sessionId: String? = null,
    ): PendingVoiceRequest =
        PendingVoiceRequest(
            profile = profile?.trim()?.ifEmpty { null },
            dashboardId = dashboardId?.trim()?.ifEmpty { null },
            expiresAtMs = nowMs() + ttlMs,
            sessionId = sessionId?.trim()?.ifEmpty { null },
        ).also { pending = it }

    @Synchronized
    fun matchesPending(
        profile: String? = null,
        dashboardId: String? = null,
        sessionId: String? = null,
    ): Boolean {
        val current = pending ?: return false
        if (!current.isFresh(nowMs())) {
            pending = null
            return false
        }
        return current.matches(profile, dashboardId, sessionId)
    }

    @Synchronized
    fun take(
        profile: String? = null,
        dashboardId: String? = null,
        sessionId: String? = null,
    ): PendingVoiceRequest? {
        val current = pending ?: return null
        if (!current.isFresh(nowMs())) {
            pending = null
            return null
        }
        if (!current.matchesWorkspace(profile, dashboardId)) {
            pending = null
            return null
        }
        if (current.sessionId != null && current.sessionId != sessionId?.trim()?.ifEmpty { null }) {
            return null
        }
        pending = null
        return current
    }

    /** Atomically consumes the waiting request if untargeted or bound to any id in [sessionIds]. */
    @Synchronized
    fun takeMatching(
        profile: String? = null,
        dashboardId: String? = null,
        sessionIds: Collection<String>,
    ): PendingVoiceRequest? {
        val current = pending ?: return null
        if (!current.isFresh(nowMs())) {
            pending = null
            return null
        }
        if (!current.matchesWorkspace(profile, dashboardId)) {
            pending = null
            return null
        }
        if (current.sessionId != null && sessionIds.none { current.sessionId == it.trim().ifEmpty { null } }) {
            return null
        }
        pending = null
        return current
    }

    @Synchronized
    fun clear() { pending = null }

    companion object {
        const val DEFAULT_TTL_MS = 30_000L
    }
}
