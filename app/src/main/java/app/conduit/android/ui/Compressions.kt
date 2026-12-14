package app.conduit.android.ui

import app.conduit.android.proto.SessionCompress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Compress Now's runs, per chat, outside any one chat screen (iOS keeps
 * `compressingSessionIDs` on its app state, AppState.swift:1390, and leaves a
 * finished run's note for its chat when that chat is no longer on screen,
 * AppState+Compression.swift:61-67). Leaving the chat no longer cancels the
 * request; opening it again shows «Compressing…» while it still runs, and the
 * outcome waits here until a screen of that chat takes it.
 *
 * Keyed like [HeldSends]: by the chat's STORED id, which outlives one screen.
 */
object Compressions {

    /** How a run ended, kept for its chat until a screen of it takes it. */
    sealed interface Outcome {
        /** Hermes answered; [result] carries its record and maybe the new transcript. */
        data class Finished(val result: SessionCompress) : Outcome

        /** The socket dropped with the request out: Hermes keeps going on its side. */
        data object Dropped : Outcome

        /** Hermes refused it, or it timed out. */
        data class Failed(val error: Throwable) : Outcome
    }

    /** Where runs go: the app's lifetime, not a screen's. Tests point it at their dispatcher. */
    @Volatile
    internal var scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _running = MutableStateFlow<Set<String>>(emptySet())

    /** Chats with a compression out right now. */
    val running: StateFlow<Set<String>> = _running.asStateFlow()

    private val _outcomes = MutableStateFlow<Map<String, Outcome>>(emptyMap())

    /** Finished runs no screen of their chat has taken yet. */
    val outcomes: StateFlow<Map<String, Outcome>> = _outcomes.asStateFlow()

    /**
     * Runs [block] for [chat] unless a run is already out for it. Returns
     * whether this call started one. A blank [chat] has nowhere to keep its
     * outcome and is refused.
     */
    fun start(chat: String, block: suspend () -> SessionCompress): Boolean {
        if (chat.isBlank()) return false
        var started = false
        _running.update { if (chat in it) it else { started = true; it + chat } }
        if (!started) return false
        _outcomes.update { it - chat }
        scope.launch {
            val outcome = try {
                Outcome.Finished(block())
            } catch (t: CancellationException) {
                _running.update { it - chat }
                throw t
            } catch (t: app.conduit.android.net.RpcSocketClosedException) {
                Outcome.Dropped
            } catch (t: Throwable) {
                Outcome.Failed(t)
            }
            // The outcome lands before the run is marked done, so a screen
            // never sees neither.
            _outcomes.update { it + (chat to outcome) }
            _running.update { it - chat }
        }
        return true
    }

    /** Takes [chat]'s finished outcome, once. */
    fun take(chat: String): Outcome? {
        var taken: Outcome? = null
        _outcomes.update { current ->
            taken = current[chat]
            if (taken == null) current else current - chat
        }
        return taken
    }

    /** Test seam. */
    internal fun clear() {
        _running.value = emptySet()
        _outcomes.value = emptyMap()
    }
}
