package app.conduit.android.calls

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tells the host a call is on, so it rings nothing meanwhile and doesn't count an answered call as missed
 * (iOS `beginHermesCallPresence` / `endHermesCallPresence`). [send] must reach only the dashboard it is given,
 * and throw when it can't.
 */
class CallPresence(private val scope: CoroutineScope, private val send: suspend (dashboardId: String?, profile: String, seconds: Int) -> Unit) {
    private class Hold(val ended: CompletableDeferred<Unit>, val job: Job)

    /** The holds on or still releasing, by dashboard and profile. */
    private val holds = mutableMapOf<Pair<String?, String>, Hold>()

    /** An answered call's hold. Settings' test call takes none. */
    fun hold(ring: IncomingCalls.Ring): () -> Unit =
        if (ring.isTest) ({}) else hold(ring.dashboardId, ring.profile ?: "default")

    /**
     * Holds from now until the returned function is called, waiting for no earlier hold. One still on for the same
     * dashboard and profile is dropped, so that its release can't undo this one; any other releases itself.
     */
    @Synchronized
    fun hold(dashboardId: String?, profile: String): () -> Unit {
        val ended = CompletableDeferred<Unit>()
        val place = dashboardId to profile
        holds.remove(place)?.job?.cancel()
        holds.values.forEach { it.ended.complete(Unit) }
        val job = scope.launch {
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
        val hold = Hold(ended, job)
        holds[place] = hold
        job.invokeOnCompletion { synchronized(this) { if (holds[place] === hold) holds.remove(place) } }
        return { ended.complete(Unit) }
    }

    /** False when the host didn't take it. An older plugin has no presence route: the call goes on without it. */
    private suspend fun tell(dashboardId: String?, profile: String, seconds: Int): Boolean = try {
        // A dropped hold says nothing more.
        currentCoroutineContext().ensureActive()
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
