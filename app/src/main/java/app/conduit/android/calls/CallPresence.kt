package app.conduit.android.calls

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tells the host a call is on, so it rings nothing meanwhile and doesn't count an answered call as missed
 * (iOS `beginHermesCallPresence` / `endHermesCallPresence`). [send] must reach only the dashboard it is given,
 * and throw when it can't.
 */
class CallPresence(private val scope: CoroutineScope, private val send: suspend (dashboardId: String?, profile: String, seconds: Int) -> Unit) {
    private var lastEnd: CompletableDeferred<Unit>? = null
    private var last: Job? = null

    /** An answered call's hold. Settings' test call takes none. */
    fun hold(ring: IncomingCalls.Ring): () -> Unit =
        if (ring.isTest) ({}) else hold(ring.dashboardId, ring.profile ?: "default")

    /** Holds from now until the returned function is called. A hold still on is released first. */
    @Synchronized
    fun hold(dashboardId: String?, profile: String): () -> Unit {
        val ended = CompletableDeferred<Unit>()
        val previous = last
        lastEnd?.complete(Unit)
        lastEnd = ended
        last = scope.launch {
            previous?.join()
            var quickRetries = QUICK_RETRIES
            do {
                // Soon again until the host has heard once: after a cold start the connection may still be resuming.
                // Not for the whole call, though: an older plugin never takes it.
                if (tell(dashboardId, profile, HOLD_SECONDS)) quickRetries = 0
                withTimeoutOrNull(if (quickRetries-- > 0) RETRY_MS else RENEWAL_MS) { ended.await() }
            } while (!ended.isCompleted)
            // After the renewal before it, so that the release lands last.
            tell(dashboardId, profile, 0)
        }
        return { ended.complete(Unit) }
    }

    /** False when the host didn't take it. An older plugin has no presence route: the call goes on without it. */
    private suspend fun tell(dashboardId: String?, profile: String, seconds: Int): Boolean = try {
        withTimeout(SEND_TIMEOUT_MS) { send(dashboardId, profile, seconds) }
        true
    } catch (e: Exception) {
        // A timeout is a CancellationException too, and only a failure.
        if (e is CancellationException && e !is TimeoutCancellationException) throw e
        Log.w("ConduitCalls", "call presence not set: ${e.message}")
        false
    }

    private companion object {
        const val HOLD_SECONDS = 90
        const val RENEWAL_MS = 30_000L
        const val RETRY_MS = 2_000L
        const val QUICK_RETRIES = 15
        const val SEND_TIMEOUT_MS = 20_000L
    }
}
