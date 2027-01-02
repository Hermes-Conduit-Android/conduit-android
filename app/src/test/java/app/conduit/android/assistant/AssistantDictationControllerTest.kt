package app.conduit.android.assistant

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import app.conduit.android.voice.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class AssistantDictationControllerTest {
    private class FakeListener : AssistantDictationListener {
        override var onLevel: ((Float) -> Unit)? = null
        override var onHearing: ((Boolean) -> Unit)? = null
        override var onPartial: ((String) -> Unit)? = null
        override var onTranscribing: (() -> Unit)? = null
        override var onReady: ((Boolean) -> Unit)? = null
        var finishCount = 0
        var mediaMuted = false; var listenCount = 0; var cancelCount = 0; var restoreCount = 0; var destroyCount = 0
        var callback: ((VoiceListener.Result) -> Unit)? = null

        override fun listen(engine: DictationEngine, words: List<String>, onResult: (VoiceListener.Result) -> Unit) {
            listenCount++; mediaMuted = true; callback = onResult
        }
        override fun finishTurn() { finishCount++ }
        override fun restoreAudioNow() { restoreCount++; mediaMuted = false }
        override fun cancel() { cancelCount++; callback = null }
        override fun destroy() { destroyCount++; callback = null }
        fun emit(result: VoiceListener.Result) { val cb = callback; callback = null; cb?.invoke(result) }
    }

    private class FakeChatPort : VoiceChatPort {
        val state = MutableStateFlow(emptyList<ChatMessage>() to false)
        override val updates = state
        override val waitsForUser = MutableStateFlow(false)
        val sent = mutableListOf<String>(); var onSend: () -> Unit = {}
        override fun send(text: String) { sent += text; onSend() }
        override fun stop() = Unit
    }

    private fun buildController(
        chat: FakeChatPort = FakeChatPort(),
        listener: FakeListener = FakeListener(),
        speaker: FakeSpeaker = FakeSpeaker(),
        speaksWithHermes: Boolean = true,
        speechRate: Float = 1.25f,
        onConfirmationWords: (Any?, String) -> AssistantConfirmationOutcome = { _, _ -> AssistantConfirmationOutcome.NotMatched },
        onBusyChatWords: (String) -> Unit = {},
        speech: AssistantSpeech = AssistantSpeech(speaker),
        onBeforeSpeak: () -> Unit = {},
    ) = AssistantDictationController(
        chat, listener, speech,
        AssistantTurn(chat, Dispatchers.Unconfined) { onBeforeSpeak(); speech.speak(it, speaksWithHermes, speechRate, isWhole = false) },
        { DictationEngine.Android },
        onConfirmationWords = onConfirmationWords,
        onBusyChatWords = onBusyChatWords,
    )

    private fun driveToSpeaking(chat: FakeChatPort, listener: FakeListener, controller: AssistantDictationController, prompt: String = "Tell me a story", reply: String = "Once upon a time...") {
        controller.start()
        listener.emit(VoiceListener.Result.Words(prompt))
        val userMsg = ChatMessage(id = "u1", role = Role.User, text = prompt)
        chat.state.value = listOf(userMsg) to true
        chat.state.value = listOf(userMsg, ChatMessage(id = "a1", role = Role.Assistant, text = reply)) to false
        assertEquals(AssistantDictationPhase.Speaking, controller.phase)
        assertTrue(controller.isAutoMuted)
    }

    @Test fun `Send waits for readiness and finishes the away turn without cancelling it`() {
        val chat = FakeChatPort(); val listener = FakeListener()
        val controller = buildController(chat, listener)
        controller.talk()
        controller.finishTalking()
        assertEquals(0, listener.finishCount)
        listener.onReady?.invoke(true)
        controller.finishTalking()
        assertEquals(1, listener.finishCount)
        assertEquals(0, listener.cancelCount)
        listener.emit(VoiceListener.Result.Words("quiet words"))
        assertEquals(listOf("quiet words"), chat.sent)
        controller.release()
    }

    @Test fun `hearing ends with listening even without a final signal from the listener`() {
        val listener = FakeListener()
        val controller = buildController(listener = listener)
        val changes = mutableListOf<Boolean>()
        controller.onHearing = { changes += it }
        controller.talk()
        listener.onLevel?.invoke(1f); assertTrue(changes.isEmpty())
        listener.onHearing?.invoke(true)
        listener.onTranscribing?.invoke()
        listener.onHearing?.invoke(true)
        assertEquals(listOf(true, false), changes)
        controller.stopTalking(); controller.talk()
        listener.onHearing?.invoke(true)
        controller.stopTalking()
        assertEquals(listOf(true, false, true, false), changes)
        controller.release()
    }

    @Test fun `full dictation loop streams partials sends turn auto-mutes while speaking and auto-unmutes after`() {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker(); var beforeSpeak = 0
        val controller = buildController(chat, listener, speaker, speaksWithHermes = true, speechRate = 1.5f) { beforeSpeak++ }

        controller.start()
        assertEquals(AssistantDictationPhase.Listening, controller.phase)
        assertFalse(controller.isListeningReady); assertFalse(controller.isMicMuted); assertFalse(controller.isAutoMuted)
        assertEquals(1, listener.listenCount)

        listener.onReady?.invoke(true); assertTrue(controller.isListeningReady)
        listener.onLevel?.invoke(0.7f); assertEquals(0.7f, controller.level, 0.001f)
        listener.onPartial?.invoke("What is on"); assertEquals("What is on", controller.liveTranscript)

        listener.emit(VoiceListener.Result.Words("What is on my calendar?"))
        assertEquals(AssistantDictationPhase.Thinking, controller.phase); assertTrue(controller.isMicMuted)
        assertEquals("", controller.liveTranscript); assertEquals("What is on my calendar?", controller.pendingUserText)
        assertEquals(listOf("What is on my calendar?"), chat.sent)

        val userMsg = ChatMessage(id = "u1", role = Role.User, text = "What is on my calendar?")
        chat.state.value = listOf(userMsg) to true
        assertEquals("", controller.pendingUserText)

        chat.state.value = listOf(userMsg, ChatMessage(id = "a1", role = Role.Assistant, text = "You have a design review at 2 PM.")) to false
        assertEquals(AssistantDictationPhase.Speaking, controller.phase); assertTrue(controller.isAutoMuted); assertTrue(controller.isMicMuted)
        assertEquals(1, listener.restoreCount); assertEquals(1, beforeSpeak)
        assertEquals(listOf(FakeSpeaker.Call("You have a design review at 2 PM.", true, 1.5f)), speaker.calls)

        speaker.finish(ReplySpeaker.Outcome.Finished)
        assertEquals(AssistantDictationPhase.Listening, controller.phase); assertFalse(controller.isAutoMuted); assertFalse(controller.isMicMuted)
        assertEquals(2, listener.listenCount)
        controller.release()
    }

    @Test fun `manual mute pauses mic and unmute resumes listening`() {
        val listener = FakeListener(); val controller = buildController(listener = listener)
        controller.start(); listener.onPartial?.invoke("Halfway through"); controller.toggleMic()
        assertTrue(controller.isManuallyMuted); assertTrue(controller.isMicMuted); assertEquals(AssistantDictationPhase.Idle, controller.phase)
        assertEquals("", controller.liveTranscript); assertEquals(1, listener.cancelCount)

        controller.toggleMic()
        assertFalse(controller.isManuallyMuted); assertFalse(controller.isMicMuted); assertEquals(AssistantDictationPhase.Listening, controller.phase)
        assertEquals(2, listener.listenCount)
        controller.release()
    }

    @Test fun `leaving turns the mic off and the reply on its way is still spoken`() {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker()
        val controller = buildController(chat, listener, speaker)
        controller.start(); listener.emit(VoiceListener.Result.Words("Tell me a story"))
        val user = ChatMessage(id = "u1", role = Role.User, text = "Tell me a story")
        chat.state.value = listOf(user) to true
        controller.leave()
        assertEquals(AssistantDictationPhase.Thinking, controller.phase)
        chat.state.value = listOf(user, ChatMessage(id = "a1", role = Role.Assistant, text = "Once upon a time")) to false
        assertEquals(listOf("Once upon a time"), speaker.calls.map { it.text })
        speaker.finish()
        assertEquals(AssistantDictationPhase.Idle, controller.phase); assertEquals(1, listener.listenCount)

        controller.comeBack(listens = true)
        assertEquals(AssistantDictationPhase.Listening, controller.phase); assertEquals(2, listener.listenCount)
        controller.release()
    }

    @Test fun `leaving while listening drops the words and keeps a paused reply paused`() {
        with(Speaking()) {
            controller.toggleMic(); assertEquals(AssistantDictationPhase.Listening, controller.phase)
            val cancelled = listener.cancelCount
            controller.leave()
            assertEquals(cancelled + 1, listener.cancelCount); assertFalse(listener.mediaMuted); assertPaused()
            controller.toggleMic(); assertPaused()
            controller.comeBack(listens = true); assertPaused()
            controller.release()
        }
    }

    @Test fun `coming back to an idle chat that starts with the keyboard doesn't listen`() {
        val listener = FakeListener(); val controller = buildController(listener = listener)
        controller.start(); controller.leave(); assertEquals(AssistantDictationPhase.Idle, controller.phase)
        controller.comeBack(listens = false)
        assertEquals(AssistantDictationPhase.Idle, controller.phase); assertEquals(1, listener.listenCount)
        controller.toggleMic(); assertEquals(AssistantDictationPhase.Listening, controller.phase)
        controller.release()
    }

    @Test fun `out of sight one talk hears one turn, and nothing else opens the mic`() {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker()
        val controller = buildController(chat, listener, speaker)
        controller.start(); controller.leave(); assertEquals(1, listener.listenCount)
        controller.setConfirmationKey("card"); controller.setConfirmationKey(null); assertEquals(1, listener.listenCount)

        controller.talk(); assertEquals(AssistantDictationPhase.Listening, controller.phase); assertEquals(2, listener.listenCount)
        listener.emit(VoiceListener.Result.Silence)
        assertEquals(AssistantDictationPhase.Idle, controller.phase); assertEquals(2, listener.listenCount)

        controller.talk(); listener.emit(VoiceListener.Result.Words("Tell me a story")); assertEquals(listOf("Tell me a story"), chat.sent)
        val user = ChatMessage(id = "u1", role = Role.User, text = "Tell me a story")
        chat.state.value = listOf(user) to true
        chat.state.value = listOf(user, ChatMessage(id = "a1", role = Role.Assistant, text = "Once upon a time")) to false
        assertEquals(listOf("Once upon a time"), speaker.calls.map { it.text }); speaker.finish()
        assertEquals(AssistantDictationPhase.Idle, controller.phase); assertEquals(3, listener.listenCount)

        controller.comeBack(listens = true); assertEquals(AssistantDictationPhase.Listening, controller.phase); assertEquals(4, listener.listenCount)
        listener.emit(VoiceListener.Result.Silence); assertEquals(5, listener.listenCount) // In sight, silence listens again as before.
        controller.release()
    }

    @Test fun `out of sight, talking pauses the reply, and stopping, silence and errors leave it paused`() = with(Speaking()) {
        val failures = mutableListOf<String>(); controller.onAwayFailure = { failures += it }
        controller.leave(); controller.talk(); assertListeningWithReplyHeld()
        controller.stopTalking(); assertPaused(); assertNull(listener.callback)
        controller.talk(); listener.emit(VoiceListener.Result.Silence); assertPaused(); assertTrue(failures.isEmpty())
        controller.talk(); listener.emit(VoiceListener.Result.Failed("No microphone")); assertPaused(); assertEquals(listOf("No microphone"), failures)
        controller.release()
    }

    @Test fun `out of sight, a tap with nothing said goes on with the reply`() = with(Speaking()) {
        controller.leave(); controller.talk(); listener.onReady?.invoke(true); assertListeningWithReplyHeld()
        controller.finishTalking(); listener.emit(VoiceListener.Result.Silence)
        assertEquals(AssistantSpeech.State.Playing, speech.state); assertEquals(AssistantDictationPhase.Speaking, controller.phase); assertFalse(listener.mediaMuted)
        controller.talk(); controller.carryOn() // Before the microphone is ready.
        assertEquals(AssistantSpeech.State.Playing, speech.state); assertNull(listener.callback)
        // The tap counts for that turn only.
        controller.talk(); listener.emit(VoiceListener.Result.Silence); assertPaused()
        controller.release()
    }

    @Test fun `talking out of sight over a reply being written sends a turn of its own`() = with(Writing()) {
        controller.leave(); controller.talk(); listener.emit(VoiceListener.Result.Words("Another one"))
        assertEquals(listOf("Tell me a story"), chat.sent); write("Once upon a time.", busy = false)
        assertEquals(listOf("Tell me a story", "Another one"), chat.sent); assertTrue(queued.isEmpty())
        controller.release()
    }

    @Test fun `coming back ends a talk, and one started from the keyboard never listens by itself`() {
        val listener = FakeListener(); val controller = buildController(listener = listener)
        controller.talk(); assertEquals(AssistantDictationPhase.Listening, controller.phase); assertTrue(controller.isAway)
        listener.emit(VoiceListener.Result.Silence); assertEquals(1, listener.listenCount)
        controller.talk(); controller.comeBack(listens = false)
        assertEquals(AssistantDictationPhase.Idle, controller.phase); assertNull(listener.callback)
        controller.release()
    }

    /** A voice loop that has just started reading its first reply aloud. */
    private inner class Speaking(
        onConfirmationWords: (Any?, String) -> AssistantConfirmationOutcome = { _, _ -> AssistantConfirmationOutcome.NotMatched },
    ) {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker(); val speech = AssistantSpeech(speaker)
        val controller = buildController(chat, listener, speaker, onConfirmationWords = onConfirmationWords, speech = speech)
        init { driveToSpeaking(chat, listener, controller) }

        fun assertPaused() {
            assertEquals(AssistantDictationPhase.Speaking, controller.phase); assertEquals(AssistantSpeech.State.Paused, speech.state)
            assertEquals(0, speaker.stopCount)
        }
        fun assertListeningWithReplyHeld() {
            assertEquals(AssistantDictationPhase.Listening, controller.phase); assertEquals(AssistantSpeech.State.Paused, speech.state)
        }
    }

    /** A voice loop whose first reply is being read while Hermes still writes it. */
    private inner class Writing(
        onConfirmationWords: (Any?, String) -> AssistantConfirmationOutcome = { _, _ -> AssistantConfirmationOutcome.NotMatched },
    ) {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker(); val speech = AssistantSpeech(speaker)
        val queued = mutableListOf<String>()
        val controller = buildController(chat, listener, speaker, onConfirmationWords = onConfirmationWords, onBusyChatWords = { speech.stop(); queued += it }, speech = speech)
        val heard get() = speaker.calls.map { it.text }
        private val user = ChatMessage(id = "u1", role = Role.User, text = "Tell me a story")

        init {
            controller.start(); listener.emit(VoiceListener.Result.Words(user.text)); write("Once upon")
            assertEquals(AssistantDictationPhase.Speaking, controller.phase); assertEquals(listOf("Once upon"), heard)
        }

        fun write(text: String, busy: Boolean = true) { chat.state.value = listOf(user, ChatMessage(id = "a1", role = Role.Assistant, text = text)) to busy }
    }

    @Test fun `a reply is read while it is written and the mic opens only after its last words`() = with(Writing()) {
        write("Once upon a time"); write("Once upon a time.", busy = false)
        assertEquals(listOf("Once upon a time."), heard); assertFalse(speaker.takesWords); assertEquals(1, listener.listenCount)
        speaker.finish(); assertEquals(AssistantDictationPhase.Listening, controller.phase)
        controller.release()
    }

    @Test fun `Talk holds a half-written reply, which goes on with what was written meanwhile`() = with(Writing()) {
        controller.toggleMic(); val cancels = listener.cancelCount
        write("Once upon a time"); assertEquals(AssistantDictationPhase.Listening, controller.phase)
        assertEquals(AssistantSpeech.State.Paused, speech.state); assertEquals(cancels, listener.cancelCount)
        listener.emit(VoiceListener.Result.Silence); assertEquals(AssistantDictationPhase.Speaking, controller.phase)
        controller.toggleMic(); write("Once upon a time.", busy = false); assertEquals(AssistantDictationPhase.Listening, controller.phase)
        controller.toggleSpeech(); assertEquals(AssistantSpeech.State.Playing, speech.state)
        assertEquals(listOf("Once upon a time."), heard)
        controller.release()
    }

    @Test fun `new words over a half-written reply end it, wait for it to be done and get their own answer read`() = with(Writing()) {
        controller.toggleMic(); listener.emit(VoiceListener.Result.Words("And shoes?"))
        assertFalse(speech.isHeld); assertEquals(AssistantDictationPhase.Thinking, controller.phase)
        assertEquals("And shoes?", controller.pendingUserText); assertEquals(1, chat.sent.size)
        write("Once upon a time"); assertEquals(1, chat.sent.size)
        write("Once upon a time.", busy = false); assertEquals(listOf("Tell me a story", "And shoes?"), chat.sent)

        val asked = chat.state.value.first + ChatMessage(id = "u2", role = Role.User, text = "And shoes?")
        chat.state.value = asked to true; assertEquals("", controller.pendingUserText)
        chat.state.value = asked + ChatMessage(id = "a2", role = Role.Assistant, text = "Red ones") to true
        assertEquals(listOf("Once upon", "Red ones"), heard); assertEquals(AssistantDictationPhase.Speaking, controller.phase); assertTrue(queued.isEmpty())
        controller.release()
    }

    @Test fun `new words still waiting are queued when the assistant closes`() = with(Writing()) {
        controller.toggleMic(); listener.emit(VoiceListener.Result.Words("And shoes?")); controller.release()
        assertEquals(listOf("And shoes?"), queued); assertEquals(1, chat.sent.size)
    }

    @Test fun `a card in the middle of a reply is listened for once the words before it are read`() = with(Writing { _, _ -> AssistantConfirmationOutcome.Handled }) {
        chat.waitsForUser.value = true; controller.setConfirmationKey("a:req-1")
        assertEquals(AssistantDictationPhase.Speaking, controller.phase)
        speaker.finish(); assertEquals(AssistantDictationPhase.Listening, controller.phase)
        listener.emit(VoiceListener.Result.Words("Yes.")); assertEquals(AssistantDictationPhase.Thinking, controller.phase)

        chat.waitsForUser.value = false; controller.setConfirmationKey(null); val restores = listener.restoreCount
        write("Once upon a time"); assertEquals(AssistantDictationPhase.Speaking, controller.phase); assertEquals(restores + 1, listener.restoreCount)
        write("Once upon a time.", busy = false); assertEquals(listOf("Once upon", " a time."), heard)
        speaker.finish(); assertEquals(AssistantDictationPhase.Listening, controller.phase)
        controller.release()
    }

    @Test fun `a question the voice loop can't answer leaves it waiting, and it listens again once the turn is over`() = with(Writing()) {
        chat.waitsForUser.value = true; speaker.finish()
        assertEquals(AssistantDictationPhase.Thinking, controller.phase); assertEquals(1, listener.listenCount)
        write("Once upon", busy = false); assertEquals(AssistantDictationPhase.Listening, controller.phase)
        controller.release()
    }

    @Test fun `a voice that fails halfway says why and doesn't start again`() = with(Writing()) {
        speaker.finish(ReplySpeaker.Outcome.Failed("Connection lost"))
        write("Once upon a time"); write("Once upon a time.", busy = false)
        assertEquals(AssistantDictationPhase.Failed("Connection lost"), controller.phase); assertEquals(listOf("Once upon"), heard)
        controller.toggleMic(); assertEquals(AssistantDictationPhase.Listening, controller.phase)
        controller.release()
    }

    @Test fun `leaving, or opening the keyboard, reads the rest of a half-written reply`() {
        with(Writing()) {
            controller.leave(); write("Once upon a time.", busy = false); assertEquals(listOf("Once upon a time."), heard)
            speaker.finish(); assertEquals(AssistantDictationPhase.Idle, controller.phase); controller.release()
        }
        with(Writing()) {
            controller.release(); write("Once upon a time.", busy = false)
            assertEquals(listOf("Once upon a time."), heard); assertTrue(speech.isHeld); assertFalse(speaker.takesWords)
        }
    }

    @Test fun `orb pauses and resumes without opening the mic then listens once the reply finishes`() = with(Speaking()) {
        controller.toggleSpeech(); assertPaused(); assertEquals(1, speaker.pauseCount)
        controller.toggleSpeech(); assertEquals(AssistantSpeech.State.Playing, speech.state); assertEquals(1, speaker.resumeCount)
        assertEquals(1, listener.listenCount)
        speaker.finish()
        assertEquals(AssistantDictationPhase.Listening, controller.phase); assertEquals(2, listener.listenCount)
        controller.release()
    }

    @Test fun `Talk pauses the reply to listen and a second tap goes back to paused`() = with(Speaking()) {
        controller.toggleMic(); assertListeningWithReplyHeld(); assertEquals(2, listener.listenCount)
        controller.toggleMic(); assertPaused(); assertFalse(controller.isManuallyMuted)
        controller.toggleMic(); assertListeningWithReplyHeld()
        controller.release()
    }

    @Test fun `silence noise and mic errors go back to paused`() = with(Speaking()) {
        listOf(VoiceListener.Result.Silence, VoiceListener.Result.Words("  "), VoiceListener.Result.Failed("Microphone busy")).forEach {
            controller.toggleMic(); val listens = listener.listenCount
            listener.emit(it)
            assertPaused(); assertEquals(listens, listener.listenCount)
        }
        controller.release()
    }

    @Test fun `orb resumes while listening after unmuting media`() = with(Speaking()) {
        controller.toggleMic(); listener.onPartial?.invoke("And what"); val late = listener.callback
        speaker.onResume = { assertTrue(listener.cancelCount > 0); assertFalse(listener.mediaMuted) }
        controller.toggleSpeech()
        assertEquals(AssistantDictationPhase.Speaking, controller.phase); assertEquals(AssistantSpeech.State.Playing, speech.state)
        assertEquals("", controller.liveTranscript)
        late?.invoke(VoiceListener.Result.Words("And what about shoes?")); assertEquals(1, chat.sent.size)
        controller.release()
    }

    @Test fun `new words end the reply only once they are sent`() = with(Speaking()) {
        chat.onSend = { assertTrue(speech.isHeld); speech.stop() }
        controller.toggleMic(); listener.emit(VoiceListener.Result.Words("And what about shoes?"))
        assertEquals(AssistantDictationPhase.Thinking, controller.phase); assertFalse(speech.isHeld); assertEquals(1, speaker.stopCount)
        controller.release()
    }

    @Test fun `a send that fails at once keeps the reply paused and the next words still go`() = with(Speaking()) {
        chat.onSend = { controller.onSendFailed() }
        controller.toggleMic(); listener.emit(VoiceListener.Result.Words("With a screenshot")); assertPaused()
        controller.toggleMic(); listener.emit(VoiceListener.Result.Words("Again"))
        assertEquals(listOf("Tell me a story", "With a screenshot", "Again"), chat.sent)
        controller.release()
    }

    @Test fun `a late send failure leaves a newer capture alone and a late send success returns to Thinking`() {
        with(Speaking { _, _ -> AssistantConfirmationOutcome.Handled }) {
            controller.toggleMic(); listener.emit(VoiceListener.Result.Words("With a screenshot"))
            controller.setConfirmationKey("a:req-1"); assertListeningWithReplyHeld()
            controller.onSendFailed(); listener.emit(VoiceListener.Result.Words("Yes")); assertPaused()
            controller.release()
        }
        with(Speaking { _, _ -> AssistantConfirmationOutcome.Handled }) {
            controller.toggleMic(); listener.emit(VoiceListener.Result.Words("With a screenshot"))
            controller.setConfirmationKey("a:req-1"); listener.emit(VoiceListener.Result.Words("Yes")); assertPaused()
            speech.stop(); assertEquals(AssistantDictationPhase.Thinking, controller.phase)
            controller.release()
        }
    }

    @Test fun `answering a card keeps the reply paused`() = with(Speaking { _, _ -> AssistantConfirmationOutcome.Handled }) {
        controller.setConfirmationKey("a:req-1"); assertEquals(1, listener.listenCount)
        controller.toggleMic(); listener.emit(VoiceListener.Result.Words("Yes"))
        assertPaused(); assertEquals(1, chat.sent.size)
        controller.release()
    }

    @Test fun `a reply that fails while the mic is on leaves it listening`() = with(Speaking()) {
        controller.toggleMic(); speaker.finish(ReplySpeaker.Outcome.Failed("Connection lost"))
        assertEquals(AssistantDictationPhase.Listening, controller.phase); assertFalse(speech.isHeld)
        controller.release()
    }

    @Test fun `opening the keyboard keeps the reply and coming back to voice keeps the mic off`() = with(Speaking()) {
        controller.release()
        assertEquals(AssistantSpeech.State.Playing, speech.state); assertEquals(0, speaker.stopCount); assertFalse(listener.mediaMuted)

        val voice = FakeListener(); val back = buildController(listener = voice, speech = speech)
        back.start(); assertEquals(AssistantDictationPhase.Speaking, back.phase); assertEquals(0, voice.listenCount)
        back.toggleMic(); assertEquals(1, voice.listenCount); back.release()
        assertEquals(AssistantSpeech.State.Paused, speech.state); assertFalse(voice.mediaMuted)

        val again = buildController(listener = voice, speech = speech)
        again.start(); assertEquals(AssistantDictationPhase.Speaking, again.phase); assertEquals(1, voice.listenCount)
        again.toggleSpeech(); speaker.finish()
        assertEquals(AssistantDictationPhase.Listening, again.phase); assertEquals(2, voice.listenCount)
        again.release()
    }

    @Test fun `pre-muting while Hermes is thinking prevents auto-unmute after reply finishes`() {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker()
        val controller = buildController(chat, listener, speaker)
        controller.start(); listener.emit(VoiceListener.Result.Words("Check status"))
        assertEquals(AssistantDictationPhase.Thinking, controller.phase)
        controller.toggleMic(); assertTrue(controller.isManuallyMuted)

        val userMsg = ChatMessage(id = "u1", role = Role.User, text = "Check status")
        chat.state.value = listOf(userMsg) to true
        chat.state.value = listOf(userMsg, ChatMessage(id = "a1", role = Role.Assistant, text = "All systems green.")) to false
        assertEquals(AssistantDictationPhase.Speaking, controller.phase)

        speaker.finish(ReplySpeaker.Outcome.Finished)
        assertEquals(AssistantDictationPhase.Idle, controller.phase); assertTrue(controller.isManuallyMuted); assertEquals(1, listener.listenCount)
        controller.release()
    }

    @Test fun `silences settle into Idle after retries and errors recover cleanly on mic tap`() {
        val listener = FakeListener(); val controller = buildController(listener = listener)
        controller.start()
        repeat(AssistantDictationController.MAXIMUM_SILENCES) { listener.emit(VoiceListener.Result.Silence) }
        assertEquals(AssistantDictationPhase.Idle, controller.phase)
        assertEquals(AssistantDictationController.MAXIMUM_SILENCES, listener.listenCount)

        controller.toggleMic(); assertEquals(AssistantDictationPhase.Listening, controller.phase)
        listener.emit(VoiceListener.Result.Failed("Microphone busy"))
        assertEquals(AssistantDictationPhase.Failed("Microphone busy"), controller.phase)
        controller.toggleMic(); assertEquals(AssistantDictationPhase.Listening, controller.phase)
        controller.release()
    }

    @Test fun `a reply that fails before any sound says why and frees the mic`() {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker().apply { startsAtOnce = false }
        val speech = AssistantSpeech(speaker); val controller = buildController(chat, listener, speaker, speech = speech)
        driveToSpeaking(chat, listener, controller); assertEquals(AssistantSpeech.State.Preparing, speech.state)

        speaker.finish(ReplySpeaker.Outcome.Failed("Connection lost"))
        assertEquals(AssistantDictationPhase.Failed("Connection lost"), controller.phase); assertFalse(speech.isHeld)
        speaker.startSound(); assertFalse(speech.isHeld) // Late sound from the failed reply changes nothing.
        controller.toggleMic(); assertEquals(AssistantDictationPhase.Listening, controller.phase)
    }

    @Test fun `onSendFailed cancels watcher and returns to Idle without duplicate sends`() {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker()
        val controller = buildController(chat, listener, speaker)
        controller.start(); listener.emit(VoiceListener.Result.Words("Send with shot"))
        assertEquals(AssistantDictationPhase.Thinking, controller.phase); assertEquals(1, chat.sent.size)

        controller.onSendFailed()
        assertEquals(AssistantDictationPhase.Idle, controller.phase); assertEquals("", controller.pendingUserText)
        chat.state.value = listOf(ChatMessage(id = "a1", role = Role.Assistant, text = "Stale")) to false
        assertTrue(speaker.calls.isEmpty())
        controller.release()
    }

    @Test fun `close stops listening and ignores late callbacks`() {
        val chat = FakeChatPort(); val listener = FakeListener()
        val controller = buildController(chat, listener)
        controller.start()
        val pendingCallback = listener.callback
        controller.close()
        assertFalse(controller.isActive); assertEquals(AssistantDictationPhase.Idle, controller.phase)
        assertTrue(listener.cancelCount >= 1)

        pendingCallback?.invoke(VoiceListener.Result.Words("Late words"))
        assertTrue(chat.sent.isEmpty()); assertEquals(AssistantDictationPhase.Idle, controller.phase)
        controller.release()
        assertEquals(1, listener.destroyCount)
    }

    @Test fun `blocking confirmation during Thinking wakes mic confirms without sending chat and speaks final reply`() {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker()
        val confirmed = mutableListOf<Pair<Any?, String>>()
        val busyRouted = mutableListOf<String>()
        val controller = buildController(
            chat, listener, speaker,
            onConfirmationWords = { key, words ->
                if (words.equals("Yes.", ignoreCase = true)) { confirmed += key to words; AssistantConfirmationOutcome.Handled }
                else AssistantConfirmationOutcome.NotMatched
            },
            onBusyChatWords = { busyRouted += it },
        )

        controller.start()
        listener.emit(VoiceListener.Result.Words("Set a 5 minute timer"))
        assertEquals(AssistantDictationPhase.Thinking, controller.phase)
        val userMsg = ChatMessage(id = "u1", role = Role.User, text = "Set a 5 minute timer")
        chat.state.value = listOf(userMsg) to true

        controller.setConfirmationKey("p:timer-1")
        assertEquals(AssistantDictationPhase.Listening, controller.phase)
        assertEquals(2, listener.listenCount)

        // Repeated unrelated speech while Hermes is blocked routes to chat without burning silence retries.
        val unrelated = listOf("Make it 10 minutes instead", "Call it tea", "Actually 12 minutes", "And remind me to check")
        unrelated.forEach { utterance ->
            listener.emit(VoiceListener.Result.Words(utterance))
            assertEquals(AssistantDictationPhase.Listening, controller.phase)
        }
        assertEquals(unrelated, busyRouted)
        assertEquals(1, chat.sent.size)
        assertEquals(2 + unrelated.size, listener.listenCount)

        // Spoken confirmation resolves card, does not send to chat, and returns to Thinking for Hermes's reply.
        listener.emit(VoiceListener.Result.Words("Yes."))
        assertEquals(listOf("p:timer-1" to "Yes."), confirmed)
        assertEquals(1, chat.sent.size)
        assertEquals(AssistantDictationPhase.Thinking, controller.phase)

        // A chained second confirmation card wakes the mic again without passing through null.
        controller.setConfirmationKey("p:timer-2")
        assertEquals(AssistantDictationPhase.Listening, controller.phase)
        listener.emit(VoiceListener.Result.Words("Yes."))
        assertEquals(listOf("p:timer-1" to "Yes.", "p:timer-2" to "Yes."), confirmed)
        assertEquals(AssistantDictationPhase.Thinking, controller.phase)

        controller.setConfirmationKey(null)
        chat.state.value = listOf(userMsg, ChatMessage(id = "a1", role = Role.Assistant, text = "Timer started for 5 minutes.")) to false
        assertEquals(AssistantDictationPhase.Speaking, controller.phase)
        assertEquals(listOf(FakeSpeaker.Call("Timer started for 5 minutes.", true, 1.25f)), speaker.calls)
        controller.release()
    }

    @Test fun `clearing confirmation by tap during turn cancels mic and resumes Thinking`() {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker()
        val controller = buildController(chat, listener, speaker)
        controller.start()
        listener.emit(VoiceListener.Result.Words("Run tests"))
        assertEquals(AssistantDictationPhase.Thinking, controller.phase)

        controller.setConfirmationKey("a:req-1")
        assertEquals(AssistantDictationPhase.Listening, controller.phase)

        controller.setConfirmationKey(null)
        assertEquals(AssistantDictationPhase.Thinking, controller.phase)
        assertTrue(listener.cancelCount >= 1)
        controller.release()
    }

    @Test fun `Hermes reply arriving while listening for confirmation cancels mic before speaking then listens again`() {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker()
        val confirmed = mutableListOf<String>()
        val controller = buildController(chat, listener, speaker, onConfirmationWords = { _, words ->
            if (words.equals("Start", ignoreCase = true)) { confirmed += words; AssistantConfirmationOutcome.Handled }
            else AssistantConfirmationOutcome.NotMatched
        })
        controller.start()
        listener.emit(VoiceListener.Result.Words("Set a 5 minute timer"))
        val userMsg = ChatMessage(id = "u1", role = Role.User, text = "Set a 5 minute timer")
        chat.state.value = listOf(userMsg) to true

        controller.setConfirmationKey("p:timer-1")
        assertEquals(AssistantDictationPhase.Listening, controller.phase)
        val cancelsBefore = listener.cancelCount

        chat.state.value = listOf(userMsg, ChatMessage(id = "a1", role = Role.Assistant, text = "Confirm the 5-minute timer.")) to false
        assertEquals(AssistantDictationPhase.Speaking, controller.phase)
        assertEquals(cancelsBefore + 1, listener.cancelCount)

        speaker.finish(ReplySpeaker.Outcome.Finished)
        assertEquals(AssistantDictationPhase.Listening, controller.phase)

        listener.emit(VoiceListener.Result.Words("Start"))
        assertEquals(listOf("Start"), confirmed)
        assertEquals(1, chat.sent.size)
        assertEquals(AssistantDictationPhase.Listening, controller.phase)

        // Unrelated follow-up after turn completion still submits to Hermes.
        listener.emit(VoiceListener.Result.Words("Make it 10 minutes instead"))
        assertEquals(listOf("Set a 5 minute timer", "Make it 10 minutes instead"), chat.sent)
        controller.release()
    }

    @Test fun `manual mute during Thinking is respected until unmuted when confirmation arrives`() {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker()
        val controller = buildController(chat, listener, speaker)
        controller.start()
        listener.emit(VoiceListener.Result.Words("Set a timer"))
        controller.toggleMic()
        assertTrue(controller.isManuallyMuted)

        controller.setConfirmationKey("p:timer-1")
        assertEquals(AssistantDictationPhase.Thinking, controller.phase)
        assertEquals(1, listener.listenCount)

        controller.toggleMic()
        assertFalse(controller.isManuallyMuted)
        assertEquals(AssistantDictationPhase.Listening, controller.phase)
        assertEquals(2, listener.listenCount)
        controller.release()
    }

    @Test fun `blank reply preserves in-flight confirmation transcription`() {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker()
        val confirmed = mutableListOf<Pair<Any?, String>>()
        val controller = buildController(chat, listener, speaker, onConfirmationWords = { key, words ->
            confirmed += key to words
            AssistantConfirmationOutcome.Handled
        })

        controller.start()
        listener.emit(VoiceListener.Result.Words("Set a timer"))
        val userMsg = ChatMessage(id = "u1", role = Role.User, text = "Set a timer")
        chat.state.value = listOf(userMsg) to true

        controller.setConfirmationKey("p:timer-1")
        assertEquals(AssistantDictationPhase.Listening, controller.phase)
        listener.onTranscribing?.invoke()
        assertEquals(AssistantDictationPhase.Transcribing, controller.phase)
        val listensBefore = listener.listenCount
        val cancelsBefore = listener.cancelCount

        // Blank turn completion must not restart the listener and drop the pending transcription.
        chat.state.value = listOf(userMsg) to false
        assertEquals(AssistantDictationPhase.Transcribing, controller.phase)
        assertEquals(listensBefore, listener.listenCount)
        assertEquals(cancelsBefore, listener.cancelCount)

        listener.emit(VoiceListener.Result.Words("Yes."))
        assertEquals(listOf("p:timer-1" to "Yes."), confirmed)
        assertEquals(AssistantDictationPhase.Listening, controller.phase)
        controller.release()
    }

    @Test fun `card transition during capture restarts listening and discards stale utterances`() {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker()
        val confirmed = mutableListOf<Pair<Any?, String>>()
        val busyRouted = mutableListOf<String>()
        val controller = buildController(
            chat, listener, speaker,
            onConfirmationWords = { key, words -> confirmed += key to words; AssistantConfirmationOutcome.Handled },
            onBusyChatWords = { busyRouted += it },
        )

        controller.start()
        listener.emit(VoiceListener.Result.Words("Run two actions"))
        val userMsg = ChatMessage(id = "u1", role = Role.User, text = "Run two actions")
        chat.state.value = listOf(userMsg) to true

        controller.setConfirmationKey("p:timer-1")
        val staleCallback = listener.callback
        val cancelsBefore = listener.cancelCount
        val listensBefore = listener.listenCount

        // Replacing card 1 with card 2 mid-capture must cancel and open a fresh listen session.
        controller.setConfirmationKey("p:timer-2")
        assertEquals(cancelsBefore + 1, listener.cancelCount)
        assertEquals(listensBefore + 1, listener.listenCount)
        assertEquals(AssistantDictationPhase.Listening, controller.phase)

        // Even if the stale callback fires anyway, it must not confirm card 2 or leak into chat.
        staleCallback?.invoke(VoiceListener.Result.Words("Yes."))
        assertTrue(confirmed.isEmpty())
        assertTrue(busyRouted.isEmpty())

        listener.emit(VoiceListener.Result.Words("Yes."))
        assertEquals(listOf("p:timer-2" to "Yes."), confirmed)
        assertEquals(AssistantDictationPhase.Thinking, controller.phase)
        controller.release()
    }

    @Test fun `stale confirmation answer does not leak into chat and re-listens`() {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker()
        val busyRouted = mutableListOf<String>()
        val controller = buildController(
            chat, listener, speaker,
            onConfirmationWords = { _, _ -> AssistantConfirmationOutcome.Stale },
            onBusyChatWords = { busyRouted += it },
        )

        controller.start()
        listener.emit(VoiceListener.Result.Words("Run command"))
        val userMsg = ChatMessage(id = "u1", role = Role.User, text = "Run command")
        chat.state.value = listOf(userMsg) to true

        controller.setConfirmationKey("a:req-1")
        val listensBefore = listener.listenCount
        listener.emit(VoiceListener.Result.Words("Yes."))
        assertTrue(busyRouted.isEmpty())
        assertEquals(1, chat.sent.size)
        assertEquals(AssistantDictationPhase.Listening, controller.phase)
        assertEquals(listensBefore + 1, listener.listenCount)
        controller.release()
    }

    @Test fun `card arriving during pre-card transcription preserves user prompt`() {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker()
        val confirmed = mutableListOf<String>()
        val controller = buildController(
            chat, listener, speaker,
            onConfirmationWords = { _, words -> confirmed += words; AssistantConfirmationOutcome.Handled },
        )

        controller.start()
        listener.onTranscribing?.invoke()
        assertEquals(AssistantDictationPhase.Transcribing, controller.phase)
        val cancelsBefore = listener.cancelCount

        controller.setConfirmationKey("p:timer-1")
        assertEquals(cancelsBefore, listener.cancelCount)
        assertEquals(AssistantDictationPhase.Transcribing, controller.phase)

        listener.emit(VoiceListener.Result.Words("Yes."))
        assertTrue(confirmed.isEmpty())
        assertEquals(listOf("Yes."), chat.sent)
        controller.release()
    }

    @Test fun `clearing confirmation after silence timeout restores Thinking during active turn`() {
        val chat = FakeChatPort(); val listener = FakeListener(); val speaker = FakeSpeaker()
        val controller = buildController(chat, listener, speaker)

        controller.start()
        listener.emit(VoiceListener.Result.Words("Run tests"))
        controller.setConfirmationKey("a:req-1")
        repeat(AssistantDictationController.MAXIMUM_SILENCES) { listener.emit(VoiceListener.Result.Silence) }
        assertEquals(AssistantDictationPhase.Idle, controller.phase)

        controller.setConfirmationKey(null)
        assertEquals(AssistantDictationPhase.Thinking, controller.phase)
        controller.release()
    }
}
