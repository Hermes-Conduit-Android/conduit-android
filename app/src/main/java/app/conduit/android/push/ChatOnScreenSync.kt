package app.conduit.android.push

import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Reports the chat currently on screen to `PUT /api/plugins/conduit_push/notifications/on-screen`
 * (Android port of iOS `AppState+ChatOnScreen.swift`), renewing every [RENEW_INTERVAL_MS]
 * while open and releasing (`hold_s = 0`) when the user leaves the chat or backgrounds Conduit.
 *
 * Serializes network writes with [sendMutex] so a release can never race ahead
 * of or overtake a newer hold. Older hosts returning 404/405/501 back off quietly.
 */
class ChatOnScreenSync(
    private val dashboard: DashboardRequest,
    private val isSignedIn: () -> Boolean,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Claim(val profile: String, val sessionIds: List<String>, val owner: Any? = null) {
        val key: ClaimKey get() = ClaimKey(profile, sessionIds)
    }
    private data class ClaimKey(val profile: String, val sessionIds: List<String>)

    private val lock = Any()
    private val sendMutex = Mutex()
    private var holdJob: Job? = null
    private var releaseJob: Job? = null
    private var base: Claim? = null
    private var overlay: Claim? = null
    private var active: ClaimKey? = null
    private val pendingReleases = LinkedHashSet<ClaimKey>()
    private var generation: Long = 0L
    private var dashboardEpoch: Long = 0L

    @Volatile
    private var unsupportedUntilMs: Long = 0L

    /** Starts/updates the on-screen hold for [sessionIds] in [profile]. */
    fun show(profile: String?, sessionIds: Collection<String>) {
        synchronized(lock) {
            base = claim(profile, sessionIds)
            applyActiveLocked()
        }
    }

    /** A full-screen overlay chat (the assistant) above [show]; it shadows [show] until cleared. */
    fun showOverlay(owner: Any?, profile: String?, sessionIds: Collection<String>) {
        synchronized(lock) {
            val next = claim(profile, sessionIds)
            if (next != null) overlay = next.copy(owner = owner)
            else if (overlay?.owner === owner) overlay = null
            applyActiveLocked()
        }
    }

    fun clearOverlay(owner: Any? = null) {
        synchronized(lock) {
            if (owner == null || overlay?.owner === owner) overlay = null
            applyActiveLocked()
        }
    }

    /** Releases the base on-screen hold (`hold_s = 0`) when no overlay is active. */
    fun clear() {
        synchronized(lock) {
            base = null
            applyActiveLocked()
        }
    }

    /** Clears endpoint backoff and any active hold (e.g. on dashboard switch or sign-out). */
    fun resetForDashboardChange() {
        unsupportedUntilMs = 0L
        synchronized(lock) {
            holdJob?.cancel()
            holdJob = null
            releaseJob?.cancel()
            releaseJob = null
            base = null
            overlay = null
            active = null
            pendingReleases.clear()
            generation += 1L
            dashboardEpoch += 1L
        }
    }

    private fun claim(profile: String?, sessionIds: Collection<String>): Claim? {
        val clean = sessionIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_SESSION_IDS)
        if (clean.isEmpty()) return null
        val targetProfile = profile?.trim()?.ifEmpty { null } ?: DirectHostPushWatcher.DEFAULT_PROFILE
        return Claim(targetProfile, clean)
    }

    private fun applyActiveLocked() {
        val next = (overlay ?: base)?.key
        if (next == active && (next == null || holdJob?.isActive == true)) return
        val previous = active
        // Queue every superseded hold so later transitions cannot drop or cancel its release.
        if (previous != null && previous != next) pendingReleases.add(previous)
        if (next != null) pendingReleases.remove(next)
        holdJob?.cancel()
        holdJob = null
        active = next
        generation += 1L
        val gen = generation
        val epoch = dashboardEpoch
        if (pendingReleases.isNotEmpty() && releaseJob?.isActive != true) {
            releaseJob = scope.launch { drainPendingReleases(epoch) }
        }
        if (next == null) return
        val waitForReleases = releaseJob
        holdJob = scope.launch {
            waitForReleases?.join()
            while (isActive) {
                sendHold(next.profile, next.sessionIds, HOLD_SECONDS, expectedEpoch = epoch, expectedGeneration = gen)
                delay(RENEW_INTERVAL_MS)
            }
        }
    }

    private suspend fun drainPendingReleases(expectedEpoch: Long) {
        while (true) {
            val next = synchronized(lock) {
                if (dashboardEpoch != expectedEpoch) {
                    pendingReleases.clear()
                    releaseJob = null
                    return@synchronized null
                }
                while (pendingReleases.isNotEmpty()) {
                    val first = pendingReleases.first()
                    pendingReleases.remove(first)
                    if (first != active) return@synchronized first
                }
                releaseJob = null
                null
            } ?: break
            sendHold(next.profile, next.sessionIds, 0, expectedEpoch = expectedEpoch, expectedGeneration = null)
        }
    }

    private suspend fun sendHold(
        profile: String,
        sessionIds: List<String>,
        holdSeconds: Int,
        expectedEpoch: Long,
        expectedGeneration: Long?,
    ) = sendMutex.withLock {
        val stale = synchronized(lock) {
            dashboardEpoch != expectedEpoch || (expectedGeneration != null && generation != expectedGeneration)
        }
        if (stale) return@withLock
        if (!isSignedIn()) return@withLock
        val nowMs = clock()
        if (nowMs < unsupportedUntilMs) return@withLock
        val body = buildJsonObject {
            put("device", DEVICE_KIND)
            put("session_ids", buildJsonArray { sessionIds.forEach { add(JsonPrimitive(it)) } })
            put("hold_s", holdSeconds)
        }
        try {
            dashboard.request("PUT", ON_SCREEN_PATH, profile, emptyList(), body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DashboardHttpException) {
            if (e.status in UNSUPPORTED_STATUSES) {
                unsupportedUntilMs = nowMs + UNSUPPORTED_BACKOFF_MS
            }
        } catch (_: Throwable) {
            // Best effort: local VisibleChat suppression still guards this phone.
        }
    }

    companion object {
        const val ON_SCREEN_PATH = "/api/plugins/conduit_push/notifications/on-screen"
        private const val DEVICE_KIND = "android"
        private const val HOLD_SECONDS = 90
        private const val RENEW_INTERVAL_MS = 30_000L
        private const val UNSUPPORTED_BACKOFF_MS = 10L * 60L * 1000L
        /** The ids of one chat; the plugin refuses more (`chat_on_screen.py` `MAX_IDS`). */
        private const val MAX_SESSION_IDS = 16
        private val UNSUPPORTED_STATUSES = setOf(404, 405, 501)
    }
}
