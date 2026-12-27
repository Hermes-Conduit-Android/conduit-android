package app.conduit.android.assistant

import androidx.compose.runtime.*
import app.conduit.android.voice.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first

/**
 * One turn of the assistant's chat, from the words going out to the end of its reply, which is read aloud while
 * it is still being written. Voice and keyboard modes share it, and it runs outside Compose, so it still hears
 * the reply while the overlay is out of sight.
 */
internal class AssistantTurn(
    private val chat: VoiceChatPort,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    /** Starts reading a reply with its first words. */
    private val read: (String) -> AssistantSpeech.Reply,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var job: Job? = null
    private var gen = 0L
    private var reading: AssistantSpeech.Reply? = null
    /** Written, but nothing in it to say yet. */
    private var unread = ""
    /** What to do with words still waiting for a running turn to end. */
    private var unsent: (() -> Unit)? = null

    var isWaiting by mutableStateOf(false); private set
    /** Its reply is being read, or paused, while more of it may still come. */
    val isReading: Boolean get() = reading?.isHeld == true

    var onChange: () -> Unit = {}
    /** The voice loop's cue that the turn is over, and whether any of its reply was read. */
    var onOver: ((wasRead: Boolean) -> Unit)? = null

    /**
     * Runs [send] and reads the reply. As in Classic, it first waits for a running turn to end, as that one's
     * reply would pass for this one's. Ended before then, it runs [orQueue] instead.
     */
    fun start(send: () -> Unit, orQueue: () -> Unit = {}, onShown: () -> Unit = {}) {
        close()
        val mine = gen
        isWaiting = true
        // Lazy, so a send that fails at once finds this job to cancel.
        val next = scope.launch(start = CoroutineStart.LAZY) {
            if (chat.updates.first().second) {
                unsent = orQueue
                chat.updates.first { (_, busy) -> !busy }
                unsent = null
            }
            val before = chat.updates.first().first.size
            send()
            // Until the chat is open its older messages are still to come, and they aren't the reply.
            chat.awaitOpen()
            val count = chat.updates.first().first.size
            val watcher = VoiceTurnWatcher(count)
            val pieces = ReplyPieces()
            launch {
                chat.waitsForUser.distinctUntilChanged().collect { waits ->
                    if (!waits || mine != gen) return@collect
                    // The words before the card can arrive together with it.
                    add(pieces.next(VoiceTurnWatcher.replyAfter(chat.updates.first().first, count)))
                    reading?.pauseWriting()
                }
            }
            chat.updates.collect { (messages, busy) ->
                if (mine != gen) return@collect
                if (messages.size > before) onShown()
                add(pieces.next(VoiceTurnWatcher.replyAfter(messages, count)))
                if (watcher.observe(messages, busy) != null) over()
            }
        }
        job = next
        onChange()
        next.start()
    }

    fun end() { if (isWaiting) { close(); onChange() } }

    private fun add(more: String) {
        if (more.isEmpty()) return
        unread += more
        // Not before there is something to say: a reply can open with a file, or be nothing else.
        if (reading == null && SpokenText.StreamFilter().append(unread).isBlank()) return
        readUnread()
    }

    private fun readUnread() {
        val text = unread
        unread = ""
        val current = reading
        if (current == null) reading = read(text) else current.append(text)
    }

    private fun over() {
        if (reading == null && SpokenText.filter(unread).isNotBlank()) readUnread()
        val wasRead = reading != null
        close()
        onOver?.invoke(wasRead)
        // Last: between thinking and speaking the reply is never over.
        onChange()
    }

    /** What was already written of the reply is still read to its end. */
    private fun close() {
        gen++; job?.cancel(); job = null; isWaiting = false
        reading?.finish(); reading = null; unread = ""
        unsent?.let { queue -> unsent = null; queue() }
    }
}
