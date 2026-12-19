package app.conduit.android.data

import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.proto.ChatMessage
import app.conduit.android.ui.HeldSends
import app.conduit.android.ui.HeldSends.isRunnableFor
import app.conduit.android.ui.certainlyNotSent
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Result of one background outbox drain pass. */
enum class DrainResult { Idle, Delivered, Retry, Deferred }

/** Serializes background delivery of [HeldSends] across JobScheduler, reconnects, unlock, and retry taps. */
class OutboxDrainController(
    private val activeDashboardScope: () -> String,
    private val isLocked: () -> Boolean,
    private val isSocketOpen: () -> Boolean,
    private val ensureConnecting: () -> Unit,
    private val awaitSocketOpen: suspend (timeoutMs: Long) -> Boolean,
    private val resumeSession: suspend (stored: String, profile: String?, expectedGeneration: Int?) -> Resumed,
    private val sendMessage: suspend (live: String, text: String, submissionId: String, expectedGeneration: Int?) -> Unit,
    private val onEntryFailed: (sessionKey: String, entry: HeldSends.Held, errorMessage: String) -> Unit = { _, _, _ -> },
    private val isChatVisible: (sessionKey: String, profile: String?, dashboardId: String?) -> Boolean = { _, _, _ -> false },
    private val onScheduleChanged: (hasPending: Boolean) -> Unit = {},
    private val sanitizeMessages: (List<ChatMessage>) -> List<ChatMessage> = { it },
    private val activeSocketGeneration: (originScope: String) -> Int? = { if (isSocketOpen()) 0 else null },
    private val reconnectTimeoutMs: Long = RECONNECT_TIMEOUT_MS,
    private val drainScope: CoroutineScope? = null,
) {
    private val mutex = Mutex()

    fun drainNow() { drainScope?.launch { drainOnce() } }

    /** Runs one serialized drain pass for off-screen chats on the active dashboard. */
    suspend fun drainOnce(): DrainResult = mutex.withLock {
        val origin = normalizeDashboardScope(activeDashboardScope()).ifEmpty { return@withLock DrainResult.Idle }
        if (isLocked()) return@withLock DrainResult.Deferred
        if (!HeldSends.hasPendingForDashboard(origin)) {
            onScheduleChanged(HeldSends.hasPendingForDashboard(origin, includeOpen = true, includeSending = true))
            return@withLock DrainResult.Idle
        }
        if (!isSocketOpen()) {
            ensureConnecting()
            val opened = awaitSocketOpen(reconnectTimeoutMs)
            abortIfChanged(origin)?.let { return@withLock it }
            if (!opened) return@withLock DrainResult.Retry
        }

        val tried = mutableSetOf<String>()
        var deliveredAny = false
        var retryNeeded = false
        while (true) {
            abortIfChanged(origin)?.let { return@withLock it }
            val key = HeldSends.claimForDrain(origin, tried) ?: break
            tried += key
            try {
                when (drainChat(key, origin)) {
                    DrainResult.Delivered -> deliveredAny = true
                    DrainResult.Retry -> retryNeeded = true
                    DrainResult.Deferred -> return@withLock DrainResult.Deferred
                    DrainResult.Idle -> if (normalizeDashboardScope(activeDashboardScope()) != origin) return@withLock DrainResult.Idle
                }
            } finally {
                HeldSends.releaseDrain(key)
            }
        }
        onScheduleChanged(HeldSends.hasPendingForDashboard(activeDashboardScope(), includeOpen = true, includeSending = true))
        when {
            retryNeeded -> DrainResult.Retry
            deliveredAny -> DrainResult.Delivered
            else -> DrainResult.Idle
        }
    }

    private suspend fun drainChat(key: String, origin: String): DrainResult {
        val first = HeldSends.all(key).firstOrNull()?.takeIf { it.isRunnableFor(origin) } ?: return DrainResult.Idle
        val expectedGen = activeSocketGeneration(origin)
            ?: return if (normalizeDashboardScope(activeDashboardScope()) != origin) DrainResult.Idle else DrainResult.Retry
        val resumed = try {
            resumeSession(key, first.profile, expectedGen)
        } catch (t: Throwable) {
            if (t is CancellationException && t !is TimeoutCancellationException) throw t
            if (isRetryableSendFailure(t)) return DrainResult.Retry
            if (normalizeDashboardScope(activeDashboardScope()) != origin) return DrainResult.Idle
            markFailedAndNotify(key, first, t)
            return DrainResult.Idle
        }

        var deliveredAny = HeldSends.reconcileArrived(
            key,
            sanitizeMessages(resumed.messages),
            dashboardScope = origin,
            profile = first.profile,
        )
        val live = (resumed.ids.live ?: resumed.ids.stored).trim().ifEmpty { return DrainResult.Retry }
        val resumedProfile = normalizeProfileScope(first.profile)

        while (true) {
            abortIfChanged(origin)?.let { return it }
            val next = HeldSends.all(key).firstOrNull()?.takeIf {
                it.isRunnableFor(origin) && !it.possiblySent && normalizeProfileScope(it.profile) == resumedProfile
            } ?: break
            if (!HeldSends.markSending(key, next.id)) {
                if (HeldSends.all(key).firstOrNull()?.id == next.id) return DrainResult.Retry else continue
            }
            try {
                sendMessage(live, next.text, next.submissionId.ifBlank { next.id }, expectedGen)
                HeldSends.remove(key, next.id)
                deliveredAny = true
            } catch (t: Throwable) {
                if (t is CancellationException && t !is TimeoutCancellationException) {
                    HeldSends.markPending(key, next.id, possiblySent = true, clearError = false)
                    throw t
                }
                val switched = normalizeDashboardScope(activeDashboardScope()) != origin
                if (isRetryableSendFailure(t) || switched) {
                    HeldSends.markPending(key, next.id, possiblySent = !certainlyNotSent(t) || next.possiblySent, clearError = false)
                    return if (switched) DrainResult.Idle else DrainResult.Retry
                }
                markFailedAndNotify(key, next, t)
                break
            }
        }
        return if (deliveredAny) DrainResult.Delivered else DrainResult.Idle
    }

    private fun abortIfChanged(origin: String): DrainResult? = when {
        normalizeDashboardScope(activeDashboardScope()) != origin -> DrainResult.Idle
        isLocked() -> DrainResult.Deferred
        else -> null
    }

    private fun markFailedAndNotify(key: String, entry: HeldSends.Held, error: Throwable) {
        val msg = dashboardErrorMessage(error)
        if (HeldSends.markFailed(key, entry.id, msg) && !isChatVisible(key, entry.profile, entry.dashboardId)) {
            onEntryFailed(key, entry.copy(status = OutboxStatus.Failed, errorMessage = msg), msg)
        }
    }

    companion object {
        const val RECONNECT_TIMEOUT_MS = 25_000L
        internal fun isRetryableSendFailure(t: Throwable): Boolean = t is IOException || t is TimeoutCancellationException
    }
}
