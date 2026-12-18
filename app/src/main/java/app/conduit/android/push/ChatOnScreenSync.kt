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
    private data class Claim(val profile: String, val sessionIds: List<String>, val owner: Any? = null)

    private val lock = Any()
    private val sendMutex = Mutex()
    private var holdJob: Job? = null
    private var base: Claim? = null
    private var overlay: Claim? = null
    private var active: Claim? = null
    private var generation: Long = 0L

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
            base = null
            overlay = null
            active = null
            generation += 1L
        }
    }

    private fun claim(profile: String?, sessionIds: Collection<String>): Claim? {
        val clean = sessionIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_SESSION_IDS)
        if (clean.isEmpty()) return null
        val targetProfile = profile?.trim()?.ifEmpty { null } ?: DirectHostPushWatcher.DEFAULT_PROFILE
        return Claim(targetProfile, clean)
    }

    private fun applyActiveLocked() {
        val next = overlay ?: base
        if (next == active && (next == null || holdJob?.isActive == true)) return
        val previous = active
        holdJob?.cancel()
        holdJob = null
        active = next
        if (next == null) {
            if (previous == null) return
            generation += 1L
            val gen = generation
            scope.launch { sendHold(previous.profile, previous.sessionIds, 0, expectedGeneration = gen) }
            return
        }
        generation += 1L
        val gen = generation
        holdJob = scope.launch {
            // Release the shadowed/replaced claim before renewing the new one.
            if (previous != null && previous != next) {
                sendHold(previous.profile, previous.sessionIds, 0, expectedGeneration = gen)
            }
            while (isActive) {
                sendHold(next.profile, next.sessionIds, HOLD_SECONDS, expectedGeneration = gen)
                delay(RENEW_INTERVAL_MS)
            }
        }
    }

    private suspend fun sendHold(
        profile: String,
        sessionIds: List<String>,
        holdSeconds: Int,
        expectedGeneration: Long,
    ) = sendMutex.withLock {
        if (synchronized(lock) { generation != expectedGeneration }) return@withLock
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
        private const val MAX_SESSION_IDS = 16
        private val UNSUPPORTED_STATUSES = setOf(404, 405, 501)
    }
}
