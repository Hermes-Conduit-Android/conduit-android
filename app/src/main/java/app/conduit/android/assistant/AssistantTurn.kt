package app.conduit.android.assistant

import androidx.compose.runtime.*
import app.conduit.android.voice.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/**
 * One turn of the assistant's chat, from the words going out to its whole reply. Voice and keyboard
 * modes share it, and it runs outside Compose, so it still hears the reply while the overlay is out of sight.
 */
internal class AssistantTurn(private val chat: VoiceChatPort, dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var job: Job? = null
    private var gen = 0L

    var isWaiting by mutableStateOf(false); private set
    var onChange: () -> Unit = {}

    /** Runs [send] and passes on the reply, without its `MEDIA:` tags; blank when there is nothing to say. */
    fun start(send: () -> Unit, onShown: () -> Unit = {}, onReply: (String) -> Unit) {
        close()
        val mine = gen
        isWaiting = true
        // Lazy, so a send that fails at once finds this job to cancel.
        val next = scope.launch(start = CoroutineStart.LAZY) {
            val before = chat.updates.first().first.size
            send()
            // Until the chat is open its older messages are still to come, and they aren't the reply.
            chat.awaitOpen()
            val watcher = VoiceTurnWatcher(chat.updates.first().first.size)
            chat.updates.collect { (messages, busy) ->
                if (mine != gen) return@collect
                if (messages.size > before) onShown()
                val reply = watcher.observe(messages, busy) as? VoiceTurnWatcher.Result.Reply ?: return@collect
                if (mine != gen) return@collect
                close()
                // Before [onChange]: between thinking and speaking the reply is never over.
                onReply(SpokenText.dropMediaTags(reply.text))
                onChange()
            }
        }
        job = next
        onChange()
        next.start()
    }

    fun end() { if (isWaiting) { close(); onChange() } }

    private fun close() { gen++; job?.cancel(); job = null; isWaiting = false }
}
