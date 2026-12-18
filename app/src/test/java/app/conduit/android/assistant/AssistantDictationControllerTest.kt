package app.conduit.android.assistant

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.voice.DictationEngine
import app.conduit.android.voice.ReplySpeaker
import app.conduit.android.voice.VoiceChatPort
import app.conduit.android.voice.VoiceListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantDictationControllerTest {

    private class FakeListener : AssistantDictationListener {
        override var onLevel: ((Float) -> Unit)? = null
        override var onPartial: ((String) -> Unit)? = null
        override var onTranscribing: (() -> Unit)? = null
        override var onReady: (() -> Unit)? = null

        var listenCount = 0
        var cancelCount = 0
        var restoreCount = 0
        var destroyCount = 0
        var lastEngine: DictationEngine? = null
        var callback: ((VoiceListener.Result) -> Unit)? = null

        override fun listen(engine: DictationEngine, words: List<String>, onResult: (VoiceListener.Result) -> Unit) {
            listenCount++
            lastEngine = engine
            callback = onResult
        }

        override fun restoreAudioNow() { restoreCount++ }
        override fun cancel() { cancelCount++; callback = null }
        override fun destroy() { destroyCount++; callback = null }

        fun emit(result: VoiceListener.Result) {
            val cb = callback
            callback = null
            cb?.invoke(result)
        }
    }

    private class FakeSpeaker : AssistantReplySpeaker {
        data class Call(val text: String, val useHermes: Boolean, val rate: Float)

        val calls = mutableListOf<Call>()
        var stopCount = 0
        var shutdownCount = 0
        var onEnd: ((ReplySpeaker.Outcome) -> Unit)? = null

        override fun speak(text: String, useHermes: Boolean, rate: Float, onEnd: (ReplySpeaker.Outcome) -> Unit) {
            calls += Call(text, useHermes, rate)
            this.onEnd = onEnd
        }

        override fun stop() {
            stopCount++
            val cb = onEnd
            onEnd = null
            cb?.invoke(ReplySpeaker.Outcome.Stopped)
        }

        override fun shutdown() {
            shutdownCount++
            stop()
        }

        fun finish(outcome: ReplySpeaker.Outcome = ReplySpeaker.Outcome.Finished) {
            val cb = onEnd
            onEnd = null
            cb?.invoke(outcome)
        }
    }

    private class FakeChatPort : VoiceChatPort {
        val state = MutableStateFlow<Pair<List<ChatMessage>, Boolean>>(emptyList<ChatMessage>() to false)
        override val updates = state
        val sent = mutableListOf<String>()
        var stopCount = 0
        override fun send(text: String) { sent += text }
        override fun stop() { stopCount++ }
    }

    private fun buildController(
        chat: FakeChatPort = FakeChatPort(),
        listener: FakeListener = FakeListener(),
        speaker: FakeSpeaker = FakeSpeaker(),
        speaksWithHermes: Boolean = true,
        speechRate: Float = 1.25f,
        onBeforeSpeak: () -> Unit = {},
    ): AssistantDictationController = AssistantDictationController(
        chat = chat,
        listener = listener,
        speaker = speaker,
        dictationEngine = { DictationEngine.Android },
        speaksWithHermes = { speaksWithHermes },
        speechRate = { speechRate },
        onBeforeSpeak = onBeforeSpeak,
        dispatcher = Dispatchers.Unconfined,
    )

    @Test
    fun `full dictation loop streams partials sends turn auto-mutes while speaking and auto-unmutes after`() {
        val chat = FakeChatPort()
        val listener = FakeListener()
        val speaker = FakeSpeaker()
        var beforeSpeakCalls = 0
        val controller = buildController(chat, listener, speaker, speaksWithHermes = true, speechRate = 1.5f) {
            beforeSpeakCalls++
        }

        controller.start()
        assertEquals(AssistantDictationPhase.Listening, controller.phase)
        assertFalse(controller.isListeningReady)
        assertFalse(controller.isMicMuted)
        assertFalse(controller.isAutoMuted)
        assertEquals(1, listener.listenCount)

        listener.onReady?.invoke()
        assertTrue(controller.isListeningReady)

        listener.onLevel?.invoke(0.7f)
        assertEquals(0.7f, controller.level, 0.001f)

        listener.onPartial?.invoke("What is on")
        assertEquals("What is on", controller.liveTranscript)

        listener.emit(VoiceListener.Result.Words("What is on my calendar?"))
        assertEquals(AssistantDictationPhase.Thinking, controller.phase)
        assertTrue(controller.isMicMuted)
        assertEquals("", controller.liveTranscript)
        assertEquals("What is on my calendar?", controller.pendingUserText)
        assertEquals(listOf("What is on my calendar?"), chat.sent)

        // Chat appends user message and starts streaming reply -> pendingUserText clears.
        val userMsg = ChatMessage(id = "u1", role = Role.User, text = "What is on my calendar?")
        chat.state.value = listOf(userMsg) to true
        assertEquals("", controller.pendingUserText)

        // Hermes finishes reply -> mic auto-mutes while ReplySpeaker speaks with configured voice & rate.
        val replyMsg = ChatMessage(id = "a1", role = Role.Assistant, text = "You have a design review at 2 PM.")
        chat.state.value = listOf(userMsg, replyMsg) to false

        assertEquals(AssistantDictationPhase.Speaking, controller.phase)
        assertTrue(controller.isAutoMuted)
        assertTrue(controller.isMicMuted)
        assertEquals(1, listener.restoreCount)
        assertEquals(1, beforeSpeakCalls)
        assertEquals(listOf(FakeSpeaker.Call("You have a design review at 2 PM.", true, 1.5f)), speaker.calls)

        // Reply finishes -> automatically unmutes and starts listening for the next turn.
        speaker.finish(ReplySpeaker.Outcome.Finished)
        assertEquals(AssistantDictationPhase.Listening, controller.phase)
        assertFalse(controller.isAutoMuted)
        assertFalse(controller.isMicMuted)
        assertEquals(2, listener.listenCount)

        controller.release()
    }

    @Test
    fun `manual mute pauses mic and unmute resumes listening`() {
        val listener = FakeListener()
        val controller = buildController(listener = listener)

        controller.start()
        listener.onPartial?.invoke("Halfway through")
        controller.toggleMic()

        assertTrue(controller.isManuallyMuted)
        assertTrue(controller.isMicMuted)
        assertEquals(AssistantDictationPhase.Idle, controller.phase)
        assertEquals("", controller.liveTranscript)
        assertEquals(1, listener.cancelCount)

        controller.toggleMic()
        assertFalse(controller.isManuallyMuted)
        assertFalse(controller.isMicMuted)
        assertEquals(AssistantDictationPhase.Listening, controller.phase)
        assertEquals(2, listener.listenCount)

        controller.release()
    }

    @Test
    fun `tapping mic while Hermes is speaking interrupts playback and listens immediately`() {
        val chat = FakeChatPort()
        val listener = FakeListener()
        val speaker = FakeSpeaker()
        val controller = buildController(chat, listener, speaker)

        controller.start()
        listener.emit(VoiceListener.Result.Words("Tell me a story"))
        val userMsg = ChatMessage(id = "u1", role = Role.User, text = "Tell me a story")
        chat.state.value = listOf(userMsg) to true
        chat.state.value = listOf(userMsg, ChatMessage(id = "a1", role = Role.Assistant, text = "Once upon a time...")) to false
        assertEquals(AssistantDictationPhase.Speaking, controller.phase)
        assertTrue(controller.isAutoMuted)

        controller.toggleMic()
        assertEquals(AssistantDictationPhase.Listening, controller.phase)
        assertFalse(controller.isAutoMuted)
        assertFalse(controller.isManuallyMuted)
        assertFalse(controller.isMicMuted)
        assertEquals(2, listener.listenCount)
        assertTrue(speaker.stopCount >= 1)

        controller.release()
    }

    @Test
    fun `tapping the orb while Hermes is speaking interrupts playback and listens immediately`() {
        val chat = FakeChatPort()
        val listener = FakeListener()
        val speaker = FakeSpeaker()
        val controller = buildController(chat, listener, speaker)

        controller.start()
        listener.emit(VoiceListener.Result.Words("Tell me a story"))
        val userMsg = ChatMessage(id = "u1", role = Role.User, text = "Tell me a story")
        chat.state.value = listOf(userMsg) to true
        chat.state.value = listOf(userMsg, ChatMessage(id = "a1", role = Role.Assistant, text = "Once upon a time...")) to false
        assertEquals(AssistantDictationPhase.Speaking, controller.phase)
        assertTrue(controller.isAutoMuted)

        controller.interruptSpeech()
        assertEquals(AssistantDictationPhase.Listening, controller.phase)
        assertFalse(controller.isAutoMuted)
        assertFalse(controller.isManuallyMuted)
        assertFalse(controller.isMicMuted)
        assertEquals(2, listener.listenCount)
        assertTrue(speaker.stopCount >= 1)

        controller.release()
    }

    @Test
    fun `pre-muting while Hermes is thinking prevents auto-unmute after reply finishes`() {
        val chat = FakeChatPort()
        val listener = FakeListener()
        val speaker = FakeSpeaker()
        val controller = buildController(chat, listener, speaker)

        controller.start()
        listener.emit(VoiceListener.Result.Words("Check status"))
        assertEquals(AssistantDictationPhase.Thinking, controller.phase)

        controller.toggleMic()
        assertTrue(controller.isManuallyMuted)

        val userMsg = ChatMessage(id = "u1", role = Role.User, text = "Check status")
        chat.state.value = listOf(userMsg) to true
        chat.state.value = listOf(userMsg, ChatMessage(id = "a1", role = Role.Assistant, text = "All systems green.")) to false
        assertEquals(AssistantDictationPhase.Speaking, controller.phase)

        speaker.finish(ReplySpeaker.Outcome.Finished)
        assertEquals(AssistantDictationPhase.Idle, controller.phase)
        assertTrue(controller.isManuallyMuted)
        assertEquals(1, listener.listenCount)

        controller.release()
    }

    @Test
    fun `silences settle into Idle after retries and errors recover cleanly on mic tap`() {
        val listener = FakeListener()
        val controller = buildController(listener = listener)

        controller.start()
        repeat(AssistantDictationController.MAXIMUM_SILENCES) {
            listener.emit(VoiceListener.Result.Silence)
        }
        assertEquals(AssistantDictationPhase.Idle, controller.phase)
        assertEquals(AssistantDictationController.MAXIMUM_SILENCES, listener.listenCount)

        controller.toggleMic()
        assertEquals(AssistantDictationPhase.Listening, controller.phase)
        listener.emit(VoiceListener.Result.Failed("Microphone busy"))
        assertEquals(AssistantDictationPhase.Failed("Microphone busy"), controller.phase)

        controller.toggleMic()
        assertEquals(AssistantDictationPhase.Listening, controller.phase)

        controller.release()
    }

    @Test
    fun `onSendFailed cancels watcher and returns to Idle without duplicate sends`() {
        val chat = FakeChatPort()
        val listener = FakeListener()
        val speaker = FakeSpeaker()
        val controller = buildController(chat, listener, speaker)

        controller.start()
        listener.emit(VoiceListener.Result.Words("Send with shot"))
        assertEquals(AssistantDictationPhase.Thinking, controller.phase)
        assertEquals(1, chat.sent.size)

        controller.onSendFailed()
        assertEquals(AssistantDictationPhase.Idle, controller.phase)
        assertEquals("", controller.pendingUserText)

        // Subsequent chat emissions must not trigger speaking after send failure.
        chat.state.value = listOf(ChatMessage(id = "a1", role = Role.Assistant, text = "Stale")) to false
        assertTrue(speaker.calls.isEmpty())

        controller.release()
    }

    @Test
    fun `close stops active speech and listening and ignores late callbacks`() {
        val chat = FakeChatPort()
        val listener = FakeListener()
        val speaker = FakeSpeaker()
        val controller = buildController(chat, listener, speaker)

        controller.start()
        val pendingCallback = listener.callback
        controller.close()

        assertFalse(controller.isActive)
        assertEquals(AssistantDictationPhase.Idle, controller.phase)
        assertTrue(listener.cancelCount >= 1)
        assertTrue(speaker.stopCount >= 1)

        pendingCallback?.invoke(VoiceListener.Result.Words("Late words"))
        assertTrue(chat.sent.isEmpty())
        assertEquals(AssistantDictationPhase.Idle, controller.phase)

        controller.release()
        assertEquals(1, listener.destroyCount)
        assertEquals(1, speaker.shutdownCount)
    }
}
