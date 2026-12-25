package app.conduit.android.assistant

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.voice.VoiceChatPort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class AssistantTurnTest {
    private val state = MutableStateFlow(emptyList<ChatMessage>() to false)
    private var open = CompletableDeferred(Unit)
    private val turn = AssistantTurn(
        object : VoiceChatPort {
            override val updates = state
            override suspend fun awaitOpen() { open.await() }
            override fun send(text: String) = Unit
            override fun stop() = Unit
        },
        Dispatchers.Unconfined,
    )
    private val user = ChatMessage(id = "u", role = Role.User, text = "Hi")

    private fun answer(text: String): String? {
        var heard: String? = null
        state.value = emptyList<ChatMessage>() to false
        turn.start(send = {}) { heard = it }
        state.value = listOf(user) to true
        state.value = listOf(user, ChatMessage(id = "a", role = Role.Assistant, text = text)) to false
        return heard
    }

    @Test fun `the reply is passed on before the turn is reported over`() {
        val events = mutableListOf<String>()
        turn.onChange = { events += "waiting=${turn.isWaiting}" }
        state.value = emptyList<ChatMessage>() to false
        turn.start(send = { events += "send" }) { events += it }
        state.value = listOf(user) to true
        assertTrue(turn.isWaiting)
        state.value = listOf(user, ChatMessage(id = "a", role = Role.Assistant, text = "Hello")) to false
        assertEquals(listOf("waiting=true", "send", "Hello", "waiting=false"), events)
    }

    @Test fun `older messages that arrive while the chat opens are not the reply`() {
        open = CompletableDeferred()
        var heard: String? = null
        turn.start(send = {}) { heard = it }
        val older = listOf(user.copy(id = "u0"), ChatMessage(id = "a0", role = Role.Assistant, text = "Yesterday"))
        state.value = older to false
        open.complete(Unit)
        assertNull(heard)
        state.value = older + user to true
        state.value = older + user + ChatMessage(id = "a", role = Role.Assistant, text = "Today") to false
        assertEquals("Today", heard)
    }

    @Test fun `a reply that is only a file has nothing to say`() {
        assertEquals("", answer("MEDIA:/tmp/picture.png")!!.trim())
        assertEquals("Here it is.", answer("Here it is.\nMEDIA:/tmp/picture.png")!!.trim())
    }

    @Test fun `a send that fails at once, or an ended turn, hears nothing more`() {
        var heard: String? = null
        turn.start(send = { turn.end() }) { heard = it }
        assertFalse(turn.isWaiting)
        state.value = listOf(user, ChatMessage(id = "a", role = Role.Assistant, text = "Late")) to false
        assertNull(heard)
    }
}
