package app.conduit.android.voice.live

import app.conduit.android.voice.SpokenText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** A chat a turn runs in: its live runtime, and the bot profile a Bot Chat lives in (null for the profile in use). */
data class LocalLiveChat(val runtimeId: String, val profile: String? = null)

/** What Hermes did with a turn's words. */
sealed interface LocalLiveSubmission {
    /** Hermes started the turn on this runtime. */
    data class Started(val runtimeId: String) : LocalLiveSubmission

    /** Hermes took the words without starting a turn for them; the call says [message] instead. */
    data class NotStarted(val message: String) : LocalLiveSubmission
}

/** What Hermes did with words put into the reply already running. */
enum class LocalLiveRedirectResult {
    /** The running reply carries on with the new words. */
    Redirected,

    /** Hermes runs the words after the reply it was finishing. */
    Queued,

    /** Nothing was running to take them: they start a turn of their own. */
    NotRunning,
}

/**
 * The chat got a turn between the runner's is-busy read and its send (iOS `VoiceThreadBusyError`).
 * Said as [LocalLiveTurnRunner.BUSY_LINE].
 */
class LocalLiveTurnBusyException : Exception()

/** A send that could not go to the chat, with the reason to say (iOS `VoiceAudioError.unavailable`). */
class LocalLiveTurnUnavailableException(val reason: String) : Exception(reason)

/**
 * What the turn runner needs from the app, in the order it asks for it (iOS
 * `LocalLiveTurnRunner.Backend`).
 *
 * Policy, supplied by step 2's adapter:
 * - [respondToApproval] decides a once/deny from the words (iOS uses
 *   `VoiceThreadRouting.heldRequestAnswer`, not ported here) and returns true when Hermes took it.
 * - [respondToClarify] answers one question of the card the reply waits on and returns the card as it
 *   stands after answering (its `spokenQuestion` describes the next open question), or null when
 *   Hermes didn't take the words.
 * - [answerWaiting] answers a yes/no card waiting on the user; true when it did.
 */
interface LocalLiveTurnBackend {
    /** The chat the next turn runs in, live: the call's chat (resumed when it isn't), or one made for a call that has none. */
    suspend fun resolveChat(): LocalLiveChat

    /** Whether a turn (typed, or from another device) runs there now. Throws when that can't be read. */
    suspend fun isBusy(chat: LocalLiveChat): Boolean

    /** Sends [text] as the chat's next spoken turn. Throws [LocalLiveTurnBusyException] when a turn got there first. */
    suspend fun submit(chat: LocalLiveChat, text: String): LocalLiveSubmission

    /** Puts [text] into the reply running on [runtimeId]. */
    suspend fun redirect(runtimeId: String, text: String): LocalLiveRedirectResult

    /** Answers the one card waiting on the user when [text] is a plain yes or no to it; true when it did. */
    suspend fun answerWaiting(text: String): Boolean = false

    /** Answers the approval the followed reply waits on ("once" or "deny"); true when Hermes took it. */
    suspend fun respondToApproval(words: String, approval: LocalLiveApprovalWait, profile: String?): Boolean = false

    /** Answers one question of the clarify the followed reply waits on; the card as it stands after, or null. */
    suspend fun respondToClarify(words: String, clarify: LocalLiveClarifyWait, sessionId: String?, profile: String?): LocalLiveClarifyWait? = null
}

/**
 * The command approval the followed reply is paused on, which the user's next yes or no answers. The
 * iOS `ApprovalActivity`'s two spoken fields; [payload] is the adapter's own object.
 */
data class LocalLiveApprovalWait(
    val payload: Any? = null,
    val description: String = "",
    val command: String = "",
)

/**
 * The clarify card the followed reply is paused on. [spokenQuestion] != null means a question is open
 * (iOS `HermesCallWaiting`'s `openQuestion`); the adapter computes it in step 2.
 */
data class LocalLiveClarifyWait(
    val payload: Any? = null,
    val requestId: String = "",
    val spokenQuestion: String? = null,
)

/** One of Hermes' events for the reply a turn follows (iOS `StreamEvent`, the Local Live half). */
sealed interface LocalLiveReplyEvent {
    val sessionId: String

    /** Hermes is writing: message start, reasoning delta, interim words, or a tool finished. */
    data class Writing(override val sessionId: String) : LocalLiveReplyEvent

    data class ToolStarted(override val sessionId: String, val name: String) : LocalLiveReplyEvent

    data class MessageDelta(override val sessionId: String, val text: String) : LocalLiveReplyEvent

    data class MessageComplete(override val sessionId: String, val content: String?) : LocalLiveReplyEvent

    data class MessageInterrupted(override val sessionId: String) : LocalLiveReplyEvent

    data class MessageError(override val sessionId: String, val message: String) : LocalLiveReplyEvent

    data class Approval(override val sessionId: String, val approval: LocalLiveApprovalWait) : LocalLiveReplyEvent

    data class Clarify(override val sessionId: String, val clarify: LocalLiveClarifyWait) : LocalLiveReplyEvent

    data class InputPrompt(override val sessionId: String) : LocalLiveReplyEvent

    data class ConnectionCard(override val sessionId: String, val opId: String, val isOpen: Boolean) : LocalLiveReplyEvent
}

/**
 * A Local Live call's turns, run as Hermes chat turns. The speech server asks for each reply through
 * the plugin (`conduit.turn`); the words go to the call's chat as a spoken turn, and Hermes' reply
 * streams back as it is written, for the server to speak. Ported from iOS
 * `Conduit/Voice/LocalLive/LocalLiveTurnRunner.swift`, Hermes-turns mode only.
 *
 * One turn at a time, as the plugin sends them. A turn that arrives while Hermes is still on the last
 * one (the user spoke again) goes into that reply as a correction, which keeps its work so far, rather
 * than starting a second turn the chat couldn't take. A cancelled turn only stops being spoken:
 * Hermes' reply still lands in the chat.
 *
 * What the reply writes to be seen (a table, code, links) isn't spoken: unless Hermes showed it with
 * `conduit_show`, it goes on the call's screen when the reply ends ([SpokenVisualSplitter]).
 *
 * [start], [observe], [cancel] and [reset] are called from the event thread; the backend's calls run
 * on [scope]. The runner's own state is guarded by a lock (reentrant, so a backend that reports an
 * event from inside a call doesn't deadlock), and no backend call is made under it. The callbacks
 * ([onDelta], [onDone], [onVisual]) run under that lock, in the order the reply's events came.
 *
 * [scope] must dispatch rather than run tasks inline (the default [Dispatchers.Default] does): turns
 * run one at a time after the last one's task, and a turn the call moved past before its task began is
 * skipped. A `Dispatchers.Unconfined` scope would run each turn inside [start].
 *
 * Not ported: agent mode (the front model and its tools), the fast model, background jobs, Watch and
 * CarPlay; `callChat`'s VoiceThreadTarget plumbing beyond [LocalLiveCallChatTarget];
 * `HermesApprovalText` extraction (the adapter trims the words it hands [LocalLiveTurnRunner.approvalLine]);
 * `HermesCallWaiting` construction and `answerValue`; `VoiceThreadRouting.heldRequestAnswer`;
 * `SessionReferenceSpeechFilter`; `MessageNormalizer` beyond the one interruption-notice string.
 */
class LocalLiveTurnRunner(
    private val backend: LocalLiveTurnBackend,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val callerName: String = FALLBACK_CALLER_NAME,
) {
    /** The plugin's open turn, still waiting for its words. */
    private class TurnState(val id: String, var spoke: Boolean)

    /** The Hermes reply the call follows, from its send until it ends. */
    private class Reply(
        var runtimeId: String,
        var profile: String?,
        val token: Any = Any(),
    ) {
        /** A correction is on its way to Hermes: its marker or the reply's end can arrive before Hermes answers. */
        var correcting = false

        /** The completion that arrived while correcting, until Hermes says what it did with the words. */
        var heldCompletion: HeldCompletion? = null

        /** A correction went into it: the marker for the words it cut off isn't its end. */
        var skipsInterruption = false

        /** Corrections Hermes queued behind it: the current reply's end isn't the one the call waits for. */
        var skipsCompletions = 0

        /** The command approval the reply is paused on. */
        var waitingApproval: LocalLiveApprovalWait? = null

        /** The question the reply is paused on. */
        var waitingQuestion: LocalLiveClarifyWait? = null
    }

    /** A completion held while correcting; [content] may be null (iOS's `String??`'s inner nil). */
    private class HeldCompletion(val content: String?)

    private val lock = Any()

    private var turn: TurnState? = null
    private var reply: Reply? = null

    /** The open turn's words, with what's to be seen kept out. */
    private val splitter = SpokenVisualSplitter()

    /** Leaves a persona's narrated actions and emoji out of what is said. */
    private val actions = SpokenActionFilter()

    /** Hermes showed something with `conduit_show` while answering the open turn. */
    private var showedCard = false

    /** What the open turn said so far ends a line (or nothing was said). */
    private var endedLine = true

    /** Connect cards the call already said wait in the chat. */
    private val saidConnections = mutableSetOf<String>()

    private var task: Job? = null

    /** Bumped by every new turn and reset, so older work stops at its next step. */
    private var generation = 0

    /** Puts Hermes' words on the socket as they come. */
    var onDelta: ((turnId: String, text: String) -> Unit)? = null

    /** The turn's words are done. */
    var onDone: ((turnId: String) -> Unit)? = null

    /** Puts what a reply wrote to be seen on the call's screen; false or null when there's no screen. */
    var onVisual: ((markdown: String) -> Boolean)? = null

    /** Whether a reply is still being followed (for tests and the trace). */
    val isFollowingReply: Boolean get() = synchronized(lock) { reply != null }

    /** Whether a correction is still on its way to Hermes (for tests). */
    val isCorrecting: Boolean get() = synchronized(lock) { reply?.correcting == true }

    fun start(turnId: String, text: String) {
        synchronized(lock) {
            // The plugin cancels a turn before sending the next: whatever is still open here has
            // nobody waiting for it.
            turn = TurnState(turnId, false)
            splitter.reset()
            actions.reset()
            showedCard = false
            endedLine = true
            generation += 1
            val gen = generation
            // After the last turn's work: one send or correction at a time, in the order the user spoke.
            val previous = task
            task = scope.launch {
                previous?.join()
                run(turnId, text, gen)
            }
        }
    }

    /**
     * Whether the turn sending now is still the newest and not cancelled, for a send that waits (a
     * chat takeover) before going out again: a turn the call moved past stops waiting and isn't sent.
     */
    fun currentTurnCheck(): () -> Boolean {
        val gen = synchronized(lock) { generation }
        val turnId = synchronized(lock) { turn?.id }
        return { synchronized(lock) { generation == gen && turn?.id == turnId } }
    }

    /** The user talked over the reply: a cancelled turn only stops being spoken (Swift semantics). */
    fun cancel(turnId: String) {
        synchronized(lock) { if (turn?.id == turnId) turn = null }
    }

    /** The connection the turns came on ended: none can be answered. The reply Hermes is writing is still followed. */
    fun dropTurn() {
        synchronized(lock) { turn = null }
    }

    /** The call ended. */
    fun reset() {
        synchronized(lock) {
            generation += 1
            task?.cancel()
            task = null
            turn = null
            reply = null
            splitter.reset()
            actions.reset()
            showedCard = false
            endedLine = true
        }
    }

    private fun currentGeneration(): Int = synchronized(lock) { generation }

    private suspend fun run(turnId: String, text: String, generation: Int) {
        // A newer turn came while this one waited: the plugin let it go.
        if (generation != currentGeneration()) return
        val words = text.trim()
        if (words.isEmpty()) {
            finish(turnId)
            return
        }
        // A yes or no to the approval the reply is paused on: Hermes takes it and the reply goes on to
        // answer this turn.
        val approval = synchronized(lock) { reply?.waitingApproval }
        if (approval != null) {
            val profile = synchronized(lock) { reply?.profile }
            if (backend.respondToApproval(words, approval, profile)) {
                synchronized(lock) { if (reply?.waitingApproval == approval) reply?.waitingApproval = null }
                return
            }
            if (generation != currentGeneration()) return
        }
        // The answer to the question the reply is paused on: the card after answering reads out its
        // next question, and the user's words go to it.
        val clarify = synchronized(lock) { reply?.waitingQuestion }
        if (clarify != null && clarify.spokenQuestion != null) {
            val runtimeId = synchronized(lock) { reply?.runtimeId }
            val profile = synchronized(lock) { reply?.profile }
            val after = backend.respondToClarify(words, clarify, runtimeId, profile)
            if (after != null) {
                if (synchronized(lock) { reply?.waitingQuestion?.requestId } != clarify.requestId) return
                val next = after.spokenQuestion
                if (next != null) {
                    synchronized(lock) { reply?.waitingQuestion = after }
                    say(next, turnId, generation)
                } else {
                    synchronized(lock) { reply?.waitingQuestion = null }
                }
                return
            }
            if (generation != currentGeneration()) return
        }
        // A yes or no to what waits on the user, answered as a tap would. When Hermes' reply is
        // paused on it, the words aren't put into the reply: it goes on and answers this turn.
        // Otherwise Hermes hears them as a turn.
        if (backend.answerWaiting(words) && synchronized(lock) { reply } != null) return
        if (generation != currentGeneration()) return
        var sentToken: Any? = null
        try {
            val running = synchronized(lock) { reply }
            if (running != null) {
                synchronized(lock) {
                    running.correcting = true
                    running.skipsInterruption = true
                }
                val result = try {
                    backend.redirect(running.runtimeId, words)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    settleCorrection(running.token, LocalLiveRedirectResult.NotRunning)
                    throw e
                }
                val startsTurn = settleCorrection(running.token, result)
                if (generation != currentGeneration() || !startsTurn) return
            }
            val chat = backend.resolveChat()
            if (generation != currentGeneration()) return
            if (backend.isBusy(chat)) {
                say(BUSY_LINE, turnId, generation)
                return
            }
            if (generation != currentGeneration()) return
            // Its events are this turn's from the send on.
            val following = Reply(chat.runtimeId, chat.profile)
            synchronized(lock) { reply = following }
            sentToken = following.token
            when (val submission = backend.submit(chat, words)) {
                is LocalLiveSubmission.Started ->
                    synchronized(lock) {
                        if (reply?.token === following.token && submission.runtimeId.isNotEmpty()) reply?.runtimeId = submission.runtimeId
                    }
                is LocalLiveSubmission.NotStarted -> {
                    synchronized(lock) { if (reply?.token === following.token) reply = null }
                    say(submission.message, turnId, generation)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val token = sentToken
            synchronized(lock) { if (token != null && reply?.token === token) reply = null }
            say(spokenFailure(e), turnId, generation)
        }
    }

    /**
     * What Hermes did with a correction: true when nothing was running to take it, so the words start
     * a turn of their own.
     */
    private fun settleCorrection(token: Any, result: LocalLiveRedirectResult): Boolean = synchronized(lock) {
        // The reply ended meanwhile (an error said so): nothing more here.
        val current = reply
        if (current == null || current.token !== token) return@synchronized false
        val held = current.heldCompletion
        current.correcting = false
        current.heldCompletion = null
        when (result) {
            // The running reply carries on with the new words; a completion that came first was the
            // cut-off reply's.
            LocalLiveRedirectResult.Redirected -> false
            // Hermes runs the words after the reply it was finishing. If that reply already ended,
            // the next completion is theirs.
            LocalLiveRedirectResult.Queued -> {
                current.skipsInterruption = false
                if (held == null) current.skipsCompletions += 1
                false
            }
            LocalLiveRedirectResult.NotRunning -> {
                reply = null
                true
            }
        }
    }

    // MARK: Hermes' events

    fun observe(event: LocalLiveReplyEvent) {
        val current = synchronized(lock) { reply } ?: return
        when (event) {
            is LocalLiveReplyEvent.Writing, is LocalLiveReplyEvent.ToolStarted -> {
                if (event.sessionId != current.runtimeId) return
                synchronized(lock) {
                    if (event is LocalLiveReplyEvent.ToolStarted && event.name == SHOW_TOOL_NAME) showedCard = true
                    val currentReply = reply ?: return@synchronized
                    // Hermes is writing again after the correction: a marker after this ends the reply.
                    if (!current.correcting) currentReply.skipsInterruption = false
                    // Writing again: whatever it waited on was answered.
                    currentReply.waitingApproval = null
                    currentReply.waitingQuestion = null
                }
            }
            is LocalLiveReplyEvent.MessageDelta -> {
                if (event.sessionId != current.runtimeId) return
                // Until Hermes takes the correction, the words are the reply the user talked over:
                // the new turn doesn't say them.
                if (current.correcting) return
                synchronized(lock) { reply?.skipsInterruption = false }
                speak(event.text)
            }
            is LocalLiveReplyEvent.MessageComplete -> {
                if (event.sessionId != current.runtimeId) return
                val content = event.content
                // The notice for a reply a correction cut off is never its answer.
                if (isInterruptionNotice(content)) return
                if (current.correcting) {
                    synchronized(lock) { reply?.heldCompletion = HeldCompletion(content) }
                    return
                }
                if (current.skipsCompletions > 0) {
                    synchronized(lock) { reply?.let { it.skipsCompletions -= 1 } }
                    return
                }
                synchronized(lock) { reply = null }
                val open = synchronized(lock) { turn }
                if (open != null && !open.spoke && content != null) speak(content)
                finishTurn()
            }
            is LocalLiveReplyEvent.MessageInterrupted -> {
                if (event.sessionId != current.runtimeId) return
                if (current.skipsInterruption) {
                    synchronized(lock) { reply?.skipsInterruption = false }
                    return
                }
                synchronized(lock) { reply = null }
                finishTurn()
            }
            is LocalLiveReplyEvent.MessageError -> {
                if (event.sessionId != current.runtimeId) return
                synchronized(lock) { reply = null }
                val open = synchronized(lock) { turn }
                if (open != null) say(ERROR_LINE, open.id, currentGeneration())
            }
            is LocalLiveReplyEvent.Approval -> {
                if (event.sessionId != current.runtimeId) return
                synchronized(lock) { reply?.waitingApproval = event.approval }
                val open = synchronized(lock) { turn } ?: return
                say(approvalLine(event.approval.description, event.approval.command), open.id, currentGeneration())
            }
            is LocalLiveReplyEvent.Clarify -> {
                if (event.sessionId != current.runtimeId) return
                synchronized(lock) { reply?.waitingQuestion = event.clarify }
                val open = synchronized(lock) { turn } ?: return
                // Hermes asks: the call reads the question out with its choices, and the user's next
                // words answer it.
                val question = event.clarify.spokenQuestion
                say(question ?: needsInputLine(), open.id, currentGeneration())
            }
            is LocalLiveReplyEvent.InputPrompt -> {
                if (event.sessionId != current.runtimeId) return
                // Hermes waits on the user: the call says where to answer, and the reply is still
                // followed for the turn after.
                val open = synchronized(lock) { turn } ?: return
                say(needsInputLine(), open.id, currentGeneration())
            }
            is LocalLiveReplyEvent.ConnectionCard -> {
                // A connect card: said once, when it opens (its updates come every few seconds).
                if (event.sessionId != current.runtimeId || !event.isOpen) return
                val open = synchronized(lock) { turn } ?: return
                val inserted = synchronized(lock) { saidConnections.add(event.opId) }
                if (!inserted) return
                say(needsInputLine(callerName), open.id, currentGeneration())
            }
        }
    }

    // MARK: Speaking

    /** Hermes' words, as they come. */
    private fun speak(text: String) {
        if (text.isEmpty()) return
        val turnId: String
        val spoken: String
        synchronized(lock) {
            val current = turn ?: return
            current.spoke = true
            turnId = current.id
            spoken = actions.feed(splitter.feed(text))
            if (spoken.isEmpty()) return
            endedLine = spoken.endsWith("\n")
        }
        onDelta?.invoke(turnId, spoken)
    }

    /** A line of the call's own instead of Hermes' reply. */
    private fun say(text: String, turnId: String, generation: Int) {
        val held: String
        synchronized(lock) {
            if (generation != this.generation || turn?.id != turnId) return
            turn?.spoke = true
            // What the reply still held ends with it: nothing of it follows the call's line. Words the
            // action filter held back for a marker that never closed were said, so they go first.
            splitter.dropSpeech()
            held = actions.finish()
        }
        if (held.isNotEmpty()) onDelta?.invoke(turnId, held + if (held.endsWith("\n")) "" else "\n")
        onDelta?.invoke(turnId, text)
        finish(turnId)
    }

    private fun finishTurn() {
        val turnId = synchronized(lock) { turn?.id } ?: return
        finish(turnId)
    }

    private fun finish(turnId: String) {
        synchronized(lock) {
            if (turn?.id != turnId) return
            val rest = actions.feed(splitter.finish()) + actions.finish()
            if (rest.isNotEmpty()) {
                endedLine = rest.endsWith("\n")
                onDelta?.invoke(turnId, rest)
            }
            // A card the model showed stands for the reply's tables and links; the files it attached
            // still go on the screen.
            val visual = if (showedCard) splitter.fileMarkdown else splitter.visualMarkdown
            if (visual.isNotEmpty() && onVisual?.invoke(visual) == true) {
                onDelta?.invoke(turnId, (if (endedLine) "" else "\n") + ON_SCREEN_LINE)
            }
            splitter.reset()
            actions.reset()
            showedCard = false
            endedLine = true
            turn = null
            onDone?.invoke(turnId)
        }
    }

    /** Whether [content] is the notice Hermes writes for a reply a user correction cut off. */
    private fun isInterruptionNotice(content: String?): Boolean =
        content != null && content.trim().equals(INTERRUPTION_NOTICE, ignoreCase = true)

    companion object {
        /** The name a call's brief gives the main bot when nothing names it (iOS `HermesCallerName.fallback`). */
        const val FALLBACK_CALLER_NAME = "Hermes"

        /** Hermes' tool that shows a card; its call means the reply's own tables and links stay off screen. */
        const val SHOW_TOOL_NAME = "conduit_show"

        const val BUSY_LINE = "Hermes is still busy in this chat. Try again in a moment."
        const val FAILURE_LINE = "Hermes couldn't take that just now."
        const val ERROR_LINE = "Hermes ran into a problem with that."
        const val ON_SCREEN_LINE = "The rest is on your screen."

        /** Hermes' own notice for a reply a user correction cut off (iOS `isUserCorrectionInterruptionNotice`). */
        const val INTERRUPTION_NOTICE = "[This response was interrupted by a user correction.]"

        /**
         * [name]: the bot that waits, as a call's brief names it. [FALLBACK_CALLER_NAME] (Hermes) for a
         * main bot nobody named.
         */
        fun needsInputLine(name: String = FALLBACK_CALLER_NAME): String =
            if (name == FALLBACK_CALLER_NAME) "Hermes needs your answer in the chat before it can go on."
            else "$name needs your answer in the chat before it can go on."

        /** The command Hermes asks to run, which a yes or no answers here. */
        fun approvalLine(description: String, command: String): String {
            val asked = description.trim()
            val what = if (asked.isEmpty()) command.trim() else asked
            val clipped = if (what.length > 200) what.substring(0, 200) + "…" else what
            return "Hermes needs your OK to go on: $clipped. Say yes to allow it once, or no."
        }

        /** What the call says when a turn couldn't go to Hermes: the reason, when the send gave one. */
        fun spokenFailure(error: Throwable): String = when {
            error is LocalLiveTurnBusyException -> BUSY_LINE
            error is LocalLiveTurnUnavailableException && error.reason.isNotEmpty() -> error.reason
            else -> FAILURE_LINE
        }

        /**
         * Where a call's next turn runs: the chat the call is attached to, or else the one it made for
         * itself, while [runtime] finds it (null: the chat was deleted); else a chat [create] makes on
         * the profile of the chat it lost, kept as the call's own for the rest of the call. `own` is
         * the call's own chat after this turn, on the runtime it was found on: a delete of the resumed
         * chat names that one, even where it has no stored id (a legacy gateway).
         */
        suspend fun callChat(
            attached: LocalLiveCallChatTarget?,
            own: LocalLiveCallChatTarget?,
            runtime: suspend (LocalLiveCallChatTarget) -> String?,
            create: suspend (profile: String?) -> LocalLiveCallChatTarget,
        ): Pair<LocalLiveChat, LocalLiveCallChatTarget?> {
            var profile: String? = null
            if (attached != null) {
                val runtimeId = runtime(attached)
                if (runtimeId != null) return LocalLiveChat(runtimeId, attached.profile) to own
                profile = attached.profile
            }
            if (own != null) {
                val runtimeId = runtime(own)
                if (runtimeId != null) {
                    return LocalLiveChat(runtimeId, own.profile) to own.copy(runtimeSessionId = runtimeId)
                }
                profile = own.profile
            }
            val made = create(profile)
            return LocalLiveChat(made.runtimeSessionId, made.profile) to made
        }
    }
}

/**
 * A chat a call's turn can run in, for [LocalLiveTurnRunner.callChat]: its live runtime (null while
 * the chat isn't resumed) and the stored id it was opened from (null for a legacy gateway).
 */
data class LocalLiveCallChatTarget(
    val runtimeSessionId: String,
    val storedSessionId: String? = null,
    val profile: String? = null,
)

/**
 * Leaves a persona's narrated actions (`*sets down the gavel*`, `_sighs_`) and emoji out of what is
 * said. Streaming port of iOS `Conduit/Voice/SpokenTextFilter.swift`: reply deltas split anywhere, so
 * an opened marker holds text back until it closes, the line ends, or the hold grows past what an
 * action plausibly is (then it is released unchanged).
 *
 * Not ported (the call's splitter and adapter have them): the nested `SpokenMediaTagFilter` (a
 * [SpokenVisualSplitter] already took the `MEDIA:` tags out) and `SessionReferenceSpeechFilter`
 * (`@session:` chat links aren't named on a call). [release] keeps the emoji and double-space
 * clean-up, with the code-point ranges [app.conduit.android.voice.VoiceModels] uses.
 */
internal class SpokenActionFilter {
    private var pending = mutableListOf<Char>()

    /** The last character released, so a marker at the start of the next delta still knows whether it sits in a word. */
    private var before: Char? = null

    fun reset() {
        pending = mutableListOf()
        before = null
    }

    /** Speakable text that can be released now. */
    fun feed(text: String): String {
        pending.addAll(text.toList())
        return drain(final = false)
    }

    /** Everything still held, at the end of the reply. */
    fun finish(): String {
        val text = drain(final = true)
        reset()
        return text
    }

    private fun drain(final: Boolean): String {
        val output = StringBuilder()
        val chars = pending
        var from = 0
        while (true) {
            val open = firstActionMarker(chars, from, if (output.isEmpty()) before else output.last())
            if (open < 0) break
            val marker = chars[open]
            for (index in from until open) output.append(chars[index])
            val afterOpen = open + 1
            when (val closing = closingMarker(marker, chars, afterOpen, final)) {
                is Closing.Close -> {
                    if (isAction(chars, afterOpen, closing.index)) output.append(' ')
                    else for (index in open..closing.index) output.append(chars[index])
                    from = closing.index + 1
                    continue
                }
                is Closing.Reopen -> {
                    // A later marker opens again before this one closes: this one is text, and
                    // scanning goes on from that one.
                    for (index in open until closing.index) output.append(chars[index])
                    from = closing.index
                    continue
                }
                Closing.None -> Unit
            }
            val hasNewline = (open until chars.size).any { chars[it] == '\n' || chars[it] == '\r' }
            if (final || chars.size - open > MAXIMUM_HELD_CHARACTERS || hasNewline) {
                // Never closed: not an action. Release the marker as text and keep scanning after it.
                output.append(marker)
                from = afterOpen
                continue
            }
            pending = chars.subList(open, chars.size).toMutableList()
            return release(output)
        }
        val last = chars.lastOrNull()
        if (!final && (last == '*' || last == '_')) {
            // A trailing run of markers may grow into "**" or open an action with the next delta: hold
            // it with the character before it.
            var run = 0
            var index = chars.size - 1
            while (index >= from && chars[index] == last) {
                run++
                index--
            }
            val keep = minOf(run + 1, chars.size - from)
            for (each in from until chars.size - keep) output.append(chars[each])
            pending = chars.subList(chars.size - keep, chars.size).toMutableList()
        } else {
            for (each in from until chars.size) output.append(chars[each])
            pending = mutableListOf()
        }
        return release(output)
    }

    private fun release(output: StringBuilder): String {
        output.lastOrNull()?.let { before = it }
        return speakable(output.toString())
    }

    /**
     * A single `*` or `_` that can open an action: not part of a doubled run (bold), not followed by a
     * space ("price * units" is a multiplication), and only at a word start (never snake_case or "2*3").
     */
    private fun firstActionMarker(chars: List<Char>, from: Int, before: Char?): Int {
        var index = from
        while (index < chars.size) {
            val character = chars[index]
            if (character != '*' && character != '_') {
                index++
                continue
            }
            val previous = if (index > from) chars[index - 1] else before
            val doubled = (index + 1 < chars.size && chars[index + 1] == character) || previous == character
            if (doubled) {
                while (index < chars.size && chars[index] == character) index++
                continue
            }
            if (index + 1 < chars.size && chars[index + 1].isWhitespace()) {
                index++
                continue
            }
            val wordStart = previous?.let { !isWordCharacter(it) } ?: true
            if (wordStart) return index
            index++
        }
        return -1
    }

    private sealed class Closing {
        data class Close(val index: Int) : Closing()
        data class Reopen(val index: Int) : Closing()
        data object None : Closing()
    }

    private fun closingMarker(marker: Char, chars: List<Char>, from: Int, final: Boolean): Closing {
        var index = from
        val limit = minOf(chars.size, from + MAXIMUM_HELD_CHARACTERS - 1)
        while (index < limit) {
            val character = chars[index]
            if (character == '\n' || character == '\r') return Closing.None
            if (character != marker) {
                index++
                continue
            }
            val next = index + 1
            if (next < chars.size && chars[next] == marker) {
                index = next + 1
                continue
            }
            // After a space it closes nothing ("width * height"), but it opens again when a word follows it.
            if (index > from && chars[index - 1].isWhitespace()) {
                if (next < chars.size && !chars[next].isWhitespace()) return Closing.Reopen(index)
                index = next
                continue
            }
            // Whether it closes ("**" doesn't, nor one inside a word like "4*5") is only known once
            // the next character arrives.
            if (next >= chars.size && !final) return Closing.None
            if (next < chars.size && isWordCharacter(chars[next]) && index > from && isWordCharacter(chars[index - 1])) {
                index = next
                continue
            }
            return Closing.Close(index)
        }
        return Closing.None
    }

    private fun isWordCharacter(character: Char): Boolean = character.isLetter() || character.isDigit()

    private fun isAction(chars: List<Char>, from: Int, to: Int): Boolean =
        chars.subList(from, to).joinToString("").split(Regex("\\s+")).count { it.isNotEmpty() } >= MINIMUM_ACTION_WORDS

    /** Removes emoji and collapses the double spaces they and dropped actions leave. */
    private fun speakable(text: String): String {
        if (text.isEmpty()) return text
        val out = StringBuilder()
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            if (!isEmoji(codePoint)) out.appendCodePoint(codePoint)
            index += Character.charCount(codePoint)
        }
        var result = out.toString()
        while (result.contains("  ")) result = result.replace("  ", " ")
        return result
    }

    /** The emoji code points [app.conduit.android.voice.VoiceModels.SpokenText] leaves out, as iOS's scalar test does. */
    private fun isEmoji(codePoint: Int): Boolean = when (codePoint) {
        0x200D, 0xFE0E, 0xFE0F, 0x20E3 -> true
        in 0x1F3FB..0x1F3FF -> true
        in 0xE0020..0xE007F -> true
        in 0x1F000..0x1FAFF -> true
        in 0x2194..0x2199, 0x21A9, 0x21AA -> true
        0x231A, 0x231B, 0x2328, 0x23CF, in 0x23E9..0x23F3, in 0x23F8..0x23FA -> true
        in 0x2600..0x27BF -> true
        in 0x2B05..0x2B07, 0x2B1B, 0x2B1C, 0x2B50, 0x2B55 -> true
        0x3030, 0x303D, 0x3297, 0x3299 -> true
        else -> false
    }

    companion object {
        /** An emphasised word or two ("*really*") is speech; an action is longer. */
        const val MINIMUM_ACTION_WORDS = 3
        const val MAXIMUM_HELD_CHARACTERS = SpokenText.MAXIMUM_HELD_CHARACTERS
    }
}
