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
    private val waits = MutableStateFlow(false)
    private var open = CompletableDeferred(Unit)
    private val speaker = FakeSpeaker()
    private val speech = AssistantSpeech(speaker)
    private val events = mutableListOf<String>()
    private val turn = AssistantTurn(
        object : VoiceChatPort {
            override val updates = state
            override val waitsForUser = waits
            override suspend fun awaitOpen() { open.await() }
            override fun send(text: String) = Unit
            override fun stop() = Unit
        },
        Dispatchers.Unconfined,
    ) { events += "read"; speech.speak(it, useHermes = true, rate = 1f, isWhole = false) }
    private val user = ChatMessage(id = "u", role = Role.User, text = "Hi")
    private fun bot(text: String, id: String = "a") = ChatMessage(id = id, role = Role.Assistant, text = text)
    private val heard get() = speaker.calls.map { it.text }

    private fun ask() { turn.start(send = {}); state.value = listOf(user) to true }
    private fun write(vararg text: String, busy: Boolean = true) { state.value = listOf(user) + text.mapIndexed { i, it -> bot(it, "a$i") } to busy }

    @Test fun `the reply is read before the turn is reported over`() {
        turn.onChange = { events += "waiting=${turn.isWaiting}" }; turn.onOver = { events += "over, read=$it" }
        turn.start(send = { events += "send" })
        state.value = listOf(user) to true
        assertTrue(turn.isWaiting)
        write("Hello", busy = false)
        assertEquals(listOf("waiting=true", "send", "read", "over, read=true", "waiting=false"), events)
    }

    @Test fun `a reply is read as it is written, across tool steps`() {
        ask(); write("Let me"); assertEquals(listOf("Let me"), heard); assertTrue(turn.isReading)
        write("Let me check."); write("Let me check.", "It is"); assertTrue(speaker.takesWords)
        write("Let me check.", "It is noon.", busy = false)
        assertEquals(listOf("Let me check.\n\nIt is noon."), heard); assertFalse(speaker.takesWords)
        assertFalse(turn.isWaiting); assertTrue(speech.isHeld)
    }

    @Test fun `words the bot rewrites are not read again`() {
        ask(); write("The answer is 4."); write("The answer is 5.", busy = false)
        assertEquals(listOf("The answer is 4."), heard); assertFalse(speaker.takesWords); assertFalse(turn.isWaiting)
    }

    @Test fun `new words after rewritten ones are read`() {
        ask(); write("The answer is 4."); write("The answer is 5. More detail.", busy = false)
        assertEquals(listOf("The answer is 4. More detail."), heard); assertFalse(speaker.takesWords); assertFalse(turn.isWaiting)
    }

    @Test fun `older messages that arrive while the chat opens are not the reply`() {
        open = CompletableDeferred()
        turn.start(send = {})
        val older = listOf(user.copy(id = "u0"), bot("Yesterday", "a0"))
        state.value = older to false
        open.complete(Unit)
        assertTrue(heard.isEmpty())
        state.value = older + user to true
        state.value = older + user + bot("Today") to false
        assertEquals(listOf("Today"), heard)
    }

    @Test fun `a reply already finished when first seen is read`() {
        turn.start(send = {}); write("Done.", busy = false)
        assertEquals(listOf("Done."), heard); assertFalse(turn.isWaiting); assertFalse(speaker.takesWords)
    }

    @Test fun `a reply that is only a file has nothing to say, also when its tag comes in pieces`() {
        var over: Boolean? = null; turn.onOver = { over = it }
        ask(); listOf("M", "MEDIA:", "MEDIA:/tmp/pic").forEach { write(it) }; write("MEDIA:/tmp/picture.png", busy = false)
        assertTrue(heard.isEmpty()); assertEquals(false, over)

        state.value = emptyList<ChatMessage>() to false
        ask(); write("MEDIA:/tmp/picture.png"); write("MEDIA:/tmp/picture.png\nHere it is.", busy = false)
        assertEquals(listOf("MEDIA:/tmp/picture.png\nHere it is."), heard) // The speaker drops the tag itself.
    }

    @Test fun `short words the filter held back are read once the reply is whole`() {
        var over: Boolean? = null; turn.onOver = { over = it }
        ask(); write("M"); assertTrue(heard.isEmpty()); write("M", busy = false); assertEquals(listOf("M"), heard); assertEquals(true, over)
    }

    @Test fun `a card ends the words before it, and the rest is read after it`() {
        ask(); write("Shall I?"); waits.value = true
        assertEquals(listOf("Shall I?"), heard); assertFalse(speaker.takesWords); assertTrue(turn.isWaiting)
        speaker.finish(); assertFalse(speech.isHeld)
        waits.value = false; write("Shall I?", "Done.", busy = false)
        assertEquals(listOf("Shall I?", "\n\nDone."), heard); assertFalse(speaker.takesWords)
    }

    @Test fun `a send that fails at once, or an ended turn, hears nothing more`() {
        turn.start(send = { turn.end() })
        assertFalse(turn.isWaiting)
        write("Late", busy = false)
        assertTrue(heard.isEmpty())

        state.value = emptyList<ChatMessage>() to false
        ask(); write("Half"); turn.end(); assertFalse(speaker.takesWords); assertTrue(speech.isHeld)
        write("Half of it", busy = false); assertEquals(listOf("Half"), heard)
    }

    @Test fun `words over a running turn go once it is done, and are queued if the turn ends before that`() {
        val sent = mutableListOf<String>()
        fun next(words: String) = turn.start(send = { sent += words }, orQueue = { sent += "queued $words" })
        write("An old reply"); next("Shoes?")
        assertTrue(sent.isEmpty()); assertTrue(turn.isWaiting)
        write("An old reply, whole", busy = false)
        assertEquals(listOf("Shoes?"), sent); assertTrue(heard.isEmpty())
        state.value = state.value.first + user.copy(id = "u2") + bot("Yes, shoes.", "a9") to false
        assertEquals(listOf("Yes, shoes."), heard)

        write("Another"); next("Hat?"); turn.end()
        assertEquals(listOf("Shoes?", "queued Hat?"), sent); assertFalse(turn.isWaiting)
    }
}
