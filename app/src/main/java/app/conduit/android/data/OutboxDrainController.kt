package app.conduit.android.data

import app.conduit.android.net.RpcSocketClosedException
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.proto.ChatMessage
import app.conduit.android.ui.HeldSendMode
import app.conduit.android.ui.HeldSends
import app.conduit.android.ui.certainlyNotSent
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Result of one background outbox drain pass. */
enum class DrainResult {
    Idle,
    Delivered,
    Retry,
    Deferred,
}

/**
 * Serializes background delivery of [HeldSends] across JobScheduler runs,
 * socket-open transitions, network callbacks, biometric unlock, and retry taps.
 */
class OutboxDrainController(
    private val activeDashboardScope: () -> String,
    private val isLocked: () -> Boolean,
    private val isSocketOpen: () -> Boolean,
    private val ensureConnecting: () -> Unit,
    private val awaitSocketOpen: suspend (timeoutMs: Long) -> Boolean,
    private val resumeSession: suspend (stored: String, profile: String?) -> Resumed,
    private val sendMessage: suspend (live: String, text: String, submissionId: String) -> Unit,
    private val onEntryFailed: (sessionKey: String, entry: HeldSends.Held, errorMessage: String) -> Unit = { _, _, _ -> },
    private val isChatVisible: (sessionKey: String, profile: String?, dashboardId: String?) -> Boolean = { _, _, _ -> false },
    private val onScheduleChanged: (hasPending: Boolean) -> Unit = {},
    private val sanitizeMessages: (List<ChatMessage>) -> List<ChatMessage> = { it },
    private val reconnectTimeoutMs: Long = RECONNECT_TIMEOUT_MS,
    private val drainScope: CoroutineScope? = null,
) {
    private val mutex = Mutex()

    /** Triggers a non-blocking drain pass on [drainScope]. */
    fun drainNow() {
        drainScope?.launch { drainOnce() }
    }

    /** Runs one serialized drain pass for off-screen chats on the active dashboard. */
    suspend fun drainOnce(): DrainResult = mutex.withLock {
        val originScope = normalizeDashboardScope(activeDashboardScope())
        if (originScope.isEmpty()) return@withLock DrainResult.Idle
        if (isLocked()) return@withLock DrainResult.Deferred
        if (!HeldSends.hasPendingForDashboard(originScope)) {
            onScheduleChanged(HeldSends.hasPendingForDashboard(originScope, includeOpen = true))
            return@withLock DrainResult.Idle
        }

        if (!isSocketOpen()) {
            ensureConnecting()
            val opened = awaitSocketOpen(reconnectTimeoutMs)
            if (normalizeDashboardScope(activeDashboardScope()) != originScope) {
                return@withLock DrainResult.Idle
            }
            if (isLocked()) return@withLock DrainResult.Deferred
            if (!opened) return@withLock DrainResult.Retry
        }

        val tried = mutableSetOf<String>()
        var deliveredAny = false
        var retryNeeded = false

        while (true) {
            if (normalizeDashboardScope(activeDashboardScope()) != originScope) {
                return@withLock DrainResult.Idle
            }
            if (isLocked()) return@withLock DrainResult.Deferred
            val key = HeldSends.claimForDrain(originScope, tried) ?: break
            tried += key
            try {
                val first = HeldSends.all(key).firstOrNull()?.takeIf { isEligible(it, originScope) } ?: continue
                val resumed = try {
                    resumeSession(key, first.profile)
                } catch (t: Throwable) {
                    if (t is CancellationException && t !is TimeoutCancellationException) throw t
                    if (isRetryableSendFailure(t)) {
                        retryNeeded = true
                        continue
                    }
                    if (normalizeDashboardScope(activeDashboardScope()) != originScope) {
                        return@withLock DrainResult.Idle
                    }
                    markFailedAndNotify(key, first, t)
                    continue
                }

                // Reconcile possibly-sent entries before delivering anything in this chat.
                val cleanMessages = sanitizeMessages(resumed.messages)
                val ambiguous = HeldSends.all(key).filter { it.possiblySent && it.status == OutboxStatus.Pending }
                val arrived = matchArrivedMessages(ambiguous, cleanMessages) { it.text }
                arrived.forEach { entry ->
                    HeldSends.remove(key, entry.id)
                    deliveredAny = true
                }
                ambiguous.filter { candidate -> arrived.none { it.id == candidate.id } }.forEach { entry ->
                    HeldSends.markPending(key, entry.id, possiblySent = false, clearError = false)
                }

                val live = (resumed.ids.live ?: resumed.ids.stored).trim()
                if (live.isEmpty()) {
                    retryNeeded = true
                    continue
                }

                while (true) {
                    if (normalizeDashboardScope(activeDashboardScope()) != originScope) {
                        return@withLock DrainResult.Idle
                    }
                    if (isLocked()) return@withLock DrainResult.Deferred
                    val next = HeldSends.all(key).firstOrNull() ?: break
                    if (!isEligible(next, originScope)) break
                    if (!HeldSends.markSending(key, next.id)) continue
                    try {
                        sendMessage(live, next.text, next.submissionId.ifBlank { next.id })
                        HeldSends.remove(key, next.id)
                        deliveredAny = true
                    } catch (t: Throwable) {
                        if (t is CancellationException && t !is TimeoutCancellationException) {
                            HeldSends.markPending(key, next.id, possiblySent = true, clearError = false)
                            throw t
                        }
                        if (isRetryableSendFailure(t)) {
                            val maybeSent = !certainlyNotSent(t)
                            HeldSends.markPending(
                                key,
                                next.id,
                                possiblySent = if (maybeSent) true else next.possiblySent,
                                clearError = false,
                            )
                            retryNeeded = true
                        } else {
                            markFailedAndNotify(key, next, t)
                        }
                        break
                    }
                }
            } finally {
                HeldSends.releaseDrain(key)
            }
        }

        onScheduleChanged(HeldSends.hasPendingForDashboard(activeDashboardScope(), includeOpen = true))
        when {
            retryNeeded -> DrainResult.Retry
            deliveredAny -> DrainResult.Delivered
            else -> DrainResult.Idle
        }
    }

    private fun markFailedAndNotify(
        key: String,
        entry: HeldSends.Held,
        error: Throwable,
    ) {
        val errorMessage = dashboardErrorMessage(error)
        val marked = HeldSends.markFailed(key, entry.id, errorMessage)
        if (marked && !isChatVisible(key, entry.profile, entry.dashboardId)) {
            onEntryFailed(
                key,
                entry.copy(status = OutboxStatus.Failed, errorMessage = errorMessage),
                errorMessage,
            )
        }
    }

    private fun isEligible(entry: HeldSends.Held, originScope: String): Boolean =
        normalizeDashboardScope(entry.dashboard) == originScope &&
            entry.mode == HeldSendMode.Send &&
            entry.status == OutboxStatus.Pending

    companion object {
        const val RECONNECT_TIMEOUT_MS = 25_000L

        internal fun isRetryableSendFailure(t: Throwable): Boolean =
            t is RpcSocketClosedException || t is TimeoutCancellationException || t is IOException
    }
}
