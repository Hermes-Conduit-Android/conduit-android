package app.conduit.android.launch

/** A queued voice launch and its target workspace (iOS `PendingVoiceIntent`). */
data class PendingVoiceRequest(val profile: String?, val dashboardId: String?, val expiresAtMs: Long) {
    /** Fresh strictly before [expiresAtMs] (matches iOS `now >= deadline` expiry). */
    fun isFresh(nowMs: Long): Boolean = nowMs < expiresAtMs

    /** Matches when each target id is absent or equals the opening chat's id. */
    fun matches(profile: String? = null, dashboardId: String? = null): Boolean =
        (this.profile == null || profile == null || this.profile == profile.trim()) &&
            (this.dashboardId == null || dashboardId == null || this.dashboardId == dashboardId.trim())
}

/**
 * One-slot mailbox for a pending voice launch (iOS `PendingVoiceIntentStore` /
 * `PendingVoiceLaunchPolicy.externalLaunchBudget`). The newest request wins,
 * taking clears it, and expired requests are dropped instead of firing later.
 */
class PendingVoiceLaunch(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val ttlMs: Long = DEFAULT_TTL_MS,
) {
    private var pending: PendingVoiceRequest? = null

    @Synchronized
    fun request(profile: String? = null, dashboardId: String? = null): PendingVoiceRequest =
        PendingVoiceRequest(
            profile = profile?.trim()?.ifEmpty { null },
            dashboardId = dashboardId?.trim()?.ifEmpty { null },
            expiresAtMs = nowMs() + ttlMs,
        ).also { pending = it }

    @Synchronized
    fun take(profile: String? = null, dashboardId: String? = null): PendingVoiceRequest? =
        pending.also { pending = null }?.takeIf { it.isFresh(nowMs()) && it.matches(profile, dashboardId) }

    @Synchronized
    fun clear() { pending = null }

    companion object {
        const val DEFAULT_TTL_MS = 30_000L
    }
}
