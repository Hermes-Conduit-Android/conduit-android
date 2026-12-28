package app.conduit.android.voice

import android.content.Context
import android.media.AudioAttributes
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.conduit.android.calls.ConduitCallManager
import app.conduit.android.data.VoiceBackend
import app.conduit.android.data.tr
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.HermesCallCopy
import app.conduit.android.proto.HermesCallOpening
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/** The chat a voice conversation talks through: its rows and busy flag, and sending. */
interface VoiceChatPort {
    /** The chat's rows and whether a turn is running, on every change. */
    val updates: Flow<Pair<List<ChatMessage>, Boolean>>
    /** The running turn can't go on before the user approves or answers something in the chat. */
    val waitsForUser: Flow<Boolean> get() = flowOf(false)
    /** Returns once the chat has its earlier messages, or can't get them. */
    suspend fun awaitOpen() {}
    fun send(text: String)
    /** Interrupts the running turn. */
    fun stop()
}

/**
 * The Classic voice conversation (iOS `VoiceConversationController`,
 * `Voice/VoiceConversationController.swift`, and `VoiceConversationSheet`):
 * Listen, send the words as a chat message, wait for Hermes' answer, speak it,
 * listen again. The chat is the same one on screen, so the whole exchange also
 * stays in the transcript, as in iOS.
 *
 * Not ported from iOS' controller: steering a running turn with push to talk, speech over Hermes' voice
 * with echo cancellation (barge-in is a tap on Interrupt), Keep Listening
 * When Locked, steering a running turn by speaking, background jobs, voice
 * photos, spoken commands ("that's all"), and the live provider modes.
 * **Not built or run:** see the PR.
 */
class VoiceConversationController(
    context: Context,
    private val prefs: VoicePrefs,
    private val backend: () -> VoiceBackend?,
    private val chat: VoiceChatPort,
    private val words: () -> List<String> = { emptyList() },
    private val preferCommunication: () -> Boolean = { ConduitCallManager.hasAnsweredTelecomCall() },
    private val pendingCallAudio: () -> (suspend () -> Boolean)? = { ConduitCallManager.pendingAudioWait() },
    answeredCall: Boolean = false,
    /** Why Hermes called, on a call it placed: said before the first listen. */
    private val callOpening: HermesCallOpening? = null,
    private val callerName: String = HermesCallCopy.DEFAULT_NAME,
    private val now: () -> Long = System::currentTimeMillis,
) : VoiceCall {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val route = if (answeredCall) null else ClassicAudioRoute(context)
    // Call audio is on for the whole conversation, and some phones give the
    // recognition microphone little or no sound while it is.
    private val listener = VoiceListener(context, backend, { preferCommunication() || route?.isActive == true })
    private val speaker = ReplySpeaker(context, backend, AudioAttributes.USAGE_VOICE_COMMUNICATION)

    override val speakerOn get() = route?.speakerOn
    override fun toggleSpeaker() { route?.toggle() }

    override var state: VoiceState by mutableStateOf(VoiceState.Idle)
        private set
    override var isMicrophonePaused by mutableStateOf(false)
        private set
    override var isOutputMuted by mutableStateOf(false)
        private set
    override var isActive by mutableStateOf(false)
        private set
    override var isListeningReady by mutableStateOf(false)
        private set
    override var hearsVoice by mutableStateOf(false)
        private set

    /** 0…1, the microphone's level while it is live. */
    override var level by mutableFloatStateOf(0f)
        private set

    /** 0…1, Hermes' or the speech server's streamed voice level while it plays. */
    override val outputLevel: Float get() = speaker.outputLevel

    /** What was said and what Hermes answered, newest last, for the call screen. */
    override var lastHeard by mutableStateOf("")
        private set
    override var lastReply by mutableStateOf("")
        private set

    private var watcherJob: Job? = null
    private var audioReadyJob: Job? = null
    /** The wait for the call's audio before the opening, and whether it is being said. */
    private var openingJob: Job? = null
    private var saysOpening = false
    private var listenAttempt = 0
    private var turnInFlight = false
    private var silences = 0

    override val interruptAvailable: Boolean get() = state == VoiceState.Speaking && !isOutputMuted

    init {
        listener.onLevel = { level = it }
        listener.onTranscribing = { state = VoiceState.Transcribing }
        // Words heard live while Hermes transcribes (shown as what was heard so far).
        listener.onPartial = { partial -> if (!prefs.pushToTalk) lastHeard = partial }
        listener.onReadyChanged = { ready -> isListeningReady = ready }
        listener.onHearing = { hearsVoice = it }
    }

    /** Opens the conversation and starts listening. */
    override fun start() {
        if (isActive) return
        isActive = true
        if (!preferCommunication()) route?.start()
        isMicrophonePaused = false
        silences = 0
        val opening = callOpening?.takeIf { !it.said && !isOutputMuted }
        if (opening == null) begin() else say(opening)
    }

    private fun begin() {
        // With push to talk every turn starts on a press.
        if (prefs.pushToTalk || isMicrophonePaused) state = VoiceState.Idle else listen()
    }

    /** Says why Hermes called, then goes on as [start] does. A speech engine that fails goes on too. */
    private fun say(opening: HermesCallOpening) {
        state = VoiceState.Speaking
        saysOpening = true
        val waitForAudio = pendingCallAudio()
        openingJob = scope.launch {
            // Speech before the call's audio route is up loses its first words.
            if (waitForAudio != null && !waitForAudio()) {
                saysOpening = false
                state = VoiceState.Idle
                return@launch
            }
            lastReply = opening.spokenBrief(callerName)
            speaker.speak(lastReply, prefs.speechOutput, 1f, onStart = { opening.said = true }) {
                // Dropped by the user, by mute or by close, it goes on as they chose. Otherwise however it ended.
                if (saysOpening && isActive) {
                    saysOpening = false
                    begin()
                }
            }
        }
    }

    /** The user moved on: the opening isn't said any more. */
    private fun dropOpening() {
        openingJob?.cancel()
        saysOpening = false
    }

    override val isPushToTalk: Boolean get() = prefs.pushToTalk
    override var isPushToTalkHeld by mutableStateOf(false)
        private set
    private var pressedAt = 0L

    /** The hold button went down: speaking stops, and the microphone is open until it is let go. */
    override fun beginPushToTalk() {
        if (!isActive || !prefs.pushToTalk || isPushToTalkHeld) return
        // A press while Hermes works waits for the reply (the iOS steer path is not ported).
        if (state == VoiceState.Thinking || state == VoiceState.Transcribing) return
        isPushToTalkHeld = true
        pressedAt = now()
        isMicrophonePaused = false
        watcherJob?.cancel()
        watcherJob = null
        if (turnInFlight) {
            turnInFlight = false
            chat.stop()
        }
        dropOpening()
        speaker.stop()
        level = 0f
        state = VoiceState.Listening
        startListening("beginPushToTalk", manual = true)
    }

    /** The hold button came up: send what was said, or drop it when [send] is false or the press was a tap. */
    override fun endPushToTalk(send: Boolean) {
        if (!isPushToTalkHeld) return
        isPushToTalkHeld = false
        isListeningReady = false
        level = 0f
        if (send && now() - pressedAt >= MINIMUM_HOLD_MS && listener.isListening && listener.isManual) {
            state = VoiceState.Transcribing
            listener.finishManual()
        } else {
            audioReadyJob?.cancel()
            audioReadyJob = null
            listener.cancel()
            state = VoiceState.Idle
        }
    }

    /** Listen (from Idle or a paused microphone). */
    override fun listen() {
        if (!isActive) return
        if (state is VoiceState.Failed && !preferCommunication()) route?.start()
        isMicrophonePaused = false
        dropOpening()
        speaker.stop()
        level = 0f
        state = VoiceState.Listening
        startListening("listen", manual = false)
    }

    private fun startListening(at: String, manual: Boolean) {
        isListeningReady = false
        hearsVoice = false
        audioReadyJob?.cancel()
        audioReadyJob = null
        val attempt = ++listenAttempt
        val engine = prefs.voiceMessageEngine()
        Log.i(VOICE_LOG_TAG, "$at dictation=${prefs.dictationEngine} voiceMessage=${prefs.voiceMessageEngineChoice} resolved=$engine")
        fun startCapture() {
            listener.listen(engine, words(), manual = manual, pause = prefs.turnPause) { handle(it, manual) }
        }
        val waitForAudio = pendingCallAudio()
        if (waitForAudio == null) {
            startCapture()
            return
        }
        audioReadyJob = scope.launch {
            val canListen = waitForAudio()
            if (attempt != listenAttempt || !isActive || isMicrophonePaused || state != VoiceState.Listening) return@launch
            if (canListen) {
                startCapture()
            } else {
                isPushToTalkHeld = false
                level = 0f
                state = VoiceState.Idle
            }
        }
    }

    private fun fail(message: String) {
        route?.stop()
        state = VoiceState.Failed(message)
    }

    private fun handle(result: VoiceListener.Result, manual: Boolean) {
        level = 0f
        isPushToTalkHeld = false
        isListeningReady = false
        when (result) {
            is VoiceListener.Result.Words -> {
                silences = 0
                submit(result.text)
            }
            VoiceListener.Result.Silence -> {
                // Continuous Conversation keeps listening through silence;
                // without it (or with push to talk) the conversation waits for a tap.
                silences++
                if (!manual && prefs.continuousConversation && !prefs.pushToTalk && silences < MAXIMUM_SILENCES) listen() else state = VoiceState.Idle
            }
            is VoiceListener.Result.Failed -> fail(result.message)
        }
    }

    internal fun submit(text: String) {
        lastHeard = text
        state = VoiceState.Thinking
        var before = 0
        watcherJob?.cancel()
        // The rows at the moment of sending: the answer is what comes after them.
        watcherJob = scope.launch {
            var watcher: VoiceTurnWatcher? = null
            var requestedStopForOldTurn = false
            val pieces = ReplyPieces()
            var stream: ReplySpeaker.Stream? = null
            fun beginIfNeeded() {
                if (stream != null) return
                if (!isActive || isOutputMuted) return
                // Flush any deferred speech-recognizer chime-tail mute before TTS/Hermes starts speaking.
                listener.restoreAudioNow()
                state = VoiceState.Speaking
                stream = speaker.beginStream(
                    // Voice conversations always play at normal speed (iOS Settings > Read Aloud).
                    output = prefs.speechOutput,
                    rate = 1f,
                    onEnd = { outcome ->
                        when (outcome) {
                            is ReplySpeaker.Outcome.Failed -> fail(outcome.message)
                            ReplySpeaker.Outcome.Stopped -> stream = null
                            ReplySpeaker.Outcome.Finished -> afterSpeech()
                        }
                    },
                )
            }
            fun appendReply(reply: String) {
                if (!isActive || isOutputMuted || isPushToTalkHeld) return
                val delta = pieces.next(reply)
                if (delta.isEmpty()) return
                lastReply = reply
                beginIfNeeded()
                stream?.append(delta)
            }
            chat.updates.collect { (messages, busy) ->
                val observing = watcher
                if (observing == null) {
                    if (busy) {
                        // Wait for an interrupted prior turn to settle before submitting
                        // the next utterance so its completion cannot settle this watcher.
                        if (!requestedStopForOldTurn) {
                            requestedStopForOldTurn = true
                            turnInFlight = false
                            chat.stop()
                        }
                        return@collect
                    }
                    before = messages.size
                    watcher = VoiceTurnWatcher(before)
                    turnInFlight = true
                    chat.send(text)
                    return@collect
                }
                val reply = VoiceTurnWatcher.replyAfter(messages, before)
                appendReply(reply)
                val result = observing.observe(messages, busy) as? VoiceTurnWatcher.Result.Reply ?: return@collect
                turnInFlight = false
                lastReply = result.text
                if (result.text.isBlank() || isOutputMuted || !isActive) {
                    stream?.cancel()
                    watcherJob?.cancel()
                    afterSpeech()
                    return@collect
                }
                if (stream == null) appendReply(result.text)
                if (stream == null && result.text.isNotEmpty()) {
                    // Muted or inactive: nothing to speak.
                    watcherJob?.cancel()
                    afterSpeech()
                    return@collect
                }
                val rest = pieces.next(result.text)
                if (rest.isNotEmpty()) stream?.append(rest)
                stream?.finish()
                watcherJob?.cancel()
            }
        }
    }

    private fun afterSpeech() {
        if (!isActive || isMicrophonePaused) { state = VoiceState.Idle; return }
        if (prefs.continuousConversation && !prefs.pushToTalk) listen() else state = VoiceState.Idle
    }

    /** Stops Hermes' speech and starts listening right away. */
    override fun interrupt() {
        if (state == VoiceState.Thinking || turnInFlight) {
            turnInFlight = false
            chat.stop()
        }
        watcherJob?.cancel()
        watcherJob = null
        listen()
    }

    /** Pauses microphone capture while keeping the voice session open. */
    override fun pauseMicrophone() {
        audioReadyJob?.cancel()
        audioReadyJob = null
        listener.cancel()
        level = 0f
        isListeningReady = false
        isMicrophonePaused = true
        if (state == VoiceState.Listening || state == VoiceState.Transcribing) state = VoiceState.Idle
    }

    override fun muteOutput(muted: Boolean) {
        isOutputMuted = muted
        if (!muted) return
        val wasOpening = saysOpening
        dropOpening()
        speaker.stop()
        if (wasOpening) begin()
    }

    /** Ends the conversation (the sheet's Close). The chat keeps what was said. */
    override fun close() {
        isActive = false
        isListeningReady = false
        turnInFlight = false
        audioReadyJob?.cancel()
        audioReadyJob = null
        watcherJob?.cancel()
        watcherJob = null
        listener.cancel()
        dropOpening()
        speaker.stop()
        route?.stop()
        level = 0f
        state = VoiceState.Idle
    }

    override fun release() {
        close()
        listener.destroy()
        speaker.shutdown()
        scope.cancel()
    }

    private companion object {
        /** Silent listens in a row before a hands-free conversation waits for a tap. */
        const val MAXIMUM_SILENCES = 4
        /** iOS `pushToTalkMinimumHold`: a shorter press is a tap, not speech. */
        const val MINIMUM_HOLD_MS = 300L
    }
}
