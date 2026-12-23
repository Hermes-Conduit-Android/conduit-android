package app.conduit.android.voice

import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Ends a forgotten live call after five silent minutes in the background, so
 * an unattended locked phone never streams an open microphone or runs up a
 * provider's bill (iOS `BackgroundVoiceInactivityWatchdog`). Speech, a reply
 * and Hermes working in the chat each start the five minutes again.
 */
class CallInactivityWatchdog(
    private val scope: CoroutineScope,
    private val timeoutMs: Long = TIMEOUT_MS,
    private val onTimeout: () -> Unit,
) {
    private var job: Job? = null

    /** Watches [call]; [chat] changes whenever Hermes writes in the call's chat. */
    fun watch(call: VoiceCall, chat: Flow<*>) {
        job?.cancel()
        val spoken = snapshotFlow { Triple(call.state, call.lastHeard, call.lastReply) }
        job = scope.launch {
            combine(spoken, chat) { said, written -> said to written }.collectLatest {
                delay(timeoutMs)
                stop()
                onTimeout()
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    companion object {
        const val TIMEOUT_MS = 5L * 60 * 1000
    }
}
