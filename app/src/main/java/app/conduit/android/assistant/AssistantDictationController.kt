package app.conduit.android.assistant

import android.content.Context
import androidx.compose.runtime.*
import app.conduit.android.data.VoiceBackend
import app.conduit.android.voice.*
import kotlinx.coroutines.*

/** Phase of the assistant overlay's dictation loop. */
sealed interface AssistantDictationPhase {
    data object Idle : AssistantDictationPhase
    data object Listening : AssistantDictationPhase
    data object Transcribing : AssistantDictationPhase
    data object Thinking : AssistantDictationPhase
    data object Speaking : AssistantDictationPhase
    data class Failed(val detail: String) : AssistantDictationPhase
}

internal interface AssistantDictationListener {
    var onLevel: ((Float) -> Unit)?
    var onPartial: ((String) -> Unit)?
    var onTranscribing: (() -> Unit)?
    var onReady: (() -> Unit)?
    fun listen(engine: DictationEngine, words: List<String>, onResult: (VoiceListener.Result) -> Unit)
    fun restoreAudioNow()
    fun cancel()
    fun destroy()
}

internal interface AssistantReplySpeaker {
    fun speak(text: String, useHermes: Boolean, rate: Float, onEnd: (ReplySpeaker.Outcome) -> Unit)
    fun stop()
    fun shutdown()
    fun handoff(adopt: (ReplySpeaker) -> Boolean): Boolean = false
}

/**
 * Dictation-first assistant loop: listen for live spoken words, send the turn to Hermes,
 * read the reply aloud while auto-muting the mic, then auto-unmute and listen again.
 */
internal class AssistantDictationController(
    private val chat: VoiceChatPort, private val listener: AssistantDictationListener,
    private val speaker: AssistantReplySpeaker, private val dictationEngine: () -> DictationEngine,
    private val speaksWithHermes: () -> Boolean, private val speechRate: () -> Float,
    private val words: () -> List<String> = { emptyList() }, private val onBeforeSpeak: () -> Unit = {},
    private val onConfirmationWords: (Any?, String) -> AssistantConfirmationOutcome = { _, _ -> AssistantConfirmationOutcome.NotMatched },
    private val onBusyChatWords: (String) -> Unit = {},
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var watcherJob: Job? = null
    private var turnGen = 0L
    private var captureGen = 0L
    private var speakingText = ""
    private var silences = 0
    private var confirmationKey: Any? = null
    private var captureConfirmationKey: Any? = null
    private val hasActiveTurn: Boolean get() = watcherJob?.isActive == true
    private val isCapturing: Boolean get() = phase == AssistantDictationPhase.Listening || phase == AssistantDictationPhase.Transcribing

    var phase by mutableStateOf<AssistantDictationPhase>(AssistantDictationPhase.Idle); private set
    var isManuallyMuted by mutableStateOf(false); private set
    var isActive by mutableStateOf(false); private set
    var isListeningReady by mutableStateOf(false); private set
    var level by mutableFloatStateOf(0f); private set
    var liveTranscript by mutableStateOf(""); private set
    var pendingUserText by mutableStateOf(""); private set

    val isAutoMuted: Boolean get() = phase == AssistantDictationPhase.Speaking
    val isMicMuted: Boolean get() = isManuallyMuted || phase != AssistantDictationPhase.Listening

    init {
        listener.onLevel = { if (phase == AssistantDictationPhase.Listening) level = it }
        listener.onPartial = { if (phase == AssistantDictationPhase.Listening && it.isNotBlank()) liveTranscript = it }
        listener.onTranscribing = { if (phase == AssistantDictationPhase.Listening) { isListeningReady = false; level = 0f; phase = AssistantDictationPhase.Transcribing } }
        listener.onReady = { if (phase == AssistantDictationPhase.Listening) isListeningReady = true }
    }

    fun start() { if (!isActive) { isActive = true; isManuallyMuted = false; silences = 0; listen() } }

    /** Toggles manual mute; tapping while Hermes speaks interrupts speech and listens immediately. */
    fun toggleMic() {
        if (!isActive) return
        when (phase) {
            AssistantDictationPhase.Listening, AssistantDictationPhase.Transcribing -> {
                isManuallyMuted = true; listener.cancel(); resetCapture()
                phase = if (hasActiveTurn) AssistantDictationPhase.Thinking else AssistantDictationPhase.Idle
            }
            AssistantDictationPhase.Thinking -> {
                isManuallyMuted = !isManuallyMuted
                if (!isManuallyMuted && confirmationKey != null) { silences = 0; listen() }
            }
            AssistantDictationPhase.Speaking -> interruptSpeech()
            AssistantDictationPhase.Idle, is AssistantDictationPhase.Failed -> { isManuallyMuted = false; silences = 0; listen() }
        }
    }

    /** Wakes the mic when a confirmation card appears (including chained cards), restarts on target change, and pauses if cleared mid-turn. */
    fun setConfirmationKey(key: Any?) {
        if (confirmationKey == key) return
        val previous = confirmationKey
        confirmationKey = key
        if (!isActive) return
        when {
            key != null && !isManuallyMuted && (phase == AssistantDictationPhase.Thinking || phase == AssistantDictationPhase.Idle) -> {
                silences = 0
                listen()
            }
            key != null && isCapturing && !isManuallyMuted && (previous != null || (phase == AssistantDictationPhase.Listening && liveTranscript.isBlank())) -> {
                silences = 0
                listener.cancel()
                listen()
            }
            key == null && isCapturing && hasActiveTurn -> {
                listener.cancel()
                resetCapture()
                phase = AssistantDictationPhase.Thinking
            }
            key == null && phase == AssistantDictationPhase.Idle && hasActiveTurn -> {
                phase = AssistantDictationPhase.Thinking
            }
            key == null && isCapturing && previous != null && !isManuallyMuted -> {
                silences = 0
                listener.cancel()
                listen()
            }
        }
    }

    /** Tapping the orb while Hermes speaks stops playback and starts listening right away. */
    fun interruptSpeech() {
        if (!isActive || phase != AssistantDictationPhase.Speaking) return
        isManuallyMuted = false; speaker.stop(); silences = 0; listen()
    }

    /** Called when outbound prompt staging/sending fails before reaching Hermes. */
    fun onSendFailed() {
        cancelWatcher(); resetCapture(); pendingUserText = ""
        if (phase == AssistantDictationPhase.Thinking) phase = AssistantDictationPhase.Idle
    }

    fun close() {
        if (!isActive) return
        isActive = false; cancelWatcher(); listener.cancel(); speaker.stop()
        resetCapture(); pendingUserText = ""; speakingText = ""; phase = AssistantDictationPhase.Idle
    }

    /** Hands live playback off to [adopt] without interrupting audio, then closes listening. */
    fun handoffSpeaking(adopt: (String, ReplySpeaker) -> Boolean): Boolean {
        if (!isActive || phase != AssistantDictationPhase.Speaking || speakingText.isBlank()) return false
        if (!speaker.handoff { adopt(speakingText, it) }) return false
        isActive = false; cancelWatcher(); listener.cancel(); resetCapture()
        pendingUserText = ""; speakingText = ""; phase = AssistantDictationPhase.Idle
        return true
    }

    fun release() { close(); listener.destroy(); speaker.shutdown(); scope.cancel() }

    private fun resetCapture() { captureGen++; isListeningReady = false; level = 0f; liveTranscript = ""; captureConfirmationKey = null }
    private fun cancelWatcher() { turnGen++; watcherJob?.cancel(); watcherJob = null }

    private fun listen() {
        if (!isActive || isManuallyMuted) return
        speakingText = ""; speaker.stop(); resetCapture(); val gen = captureGen; captureConfirmationKey = confirmationKey; phase = AssistantDictationPhase.Listening
        listener.listen(dictationEngine(), words()) { result -> handleResult(gen, result) }
    }

    private fun handleResult(gen: Long, result: VoiceListener.Result) {
        if (gen != captureGen) return
        level = 0f; isListeningReady = false
        val captureKey = captureConfirmationKey
        captureConfirmationKey = null
        if (!isActive || phase == AssistantDictationPhase.Thinking || phase == AssistantDictationPhase.Speaking) return
        when (result) {
            is VoiceListener.Result.Words -> result.text.trim().let { spoken ->
                if (spoken.isEmpty()) { handleSilence(); return }
                val outcome = if (captureKey != null && captureKey == confirmationKey) {
                    onConfirmationWords(captureKey, spoken)
                } else null
                when {
                    outcome == AssistantConfirmationOutcome.Handled -> {
                        silences = 0; liveTranscript = ""
                        if (hasActiveTurn) phase = AssistantDictationPhase.Thinking else afterSpeech()
                    }
                    outcome == AssistantConfirmationOutcome.Stale || (captureKey != null && captureKey != confirmationKey) -> {
                        // The card changed or settled before the answer started; retry without leaking to chat.
                        silences = 0; liveTranscript = ""
                        when {
                            !isManuallyMuted && (confirmationKey != null || !hasActiveTurn) -> listen()
                            hasActiveTurn -> phase = AssistantDictationPhase.Thinking
                            else -> phase = AssistantDictationPhase.Idle
                        }
                    }
                    hasActiveTurn -> {
                        silences = 0; liveTranscript = ""
                        onBusyChatWords(spoken)
                        if (confirmationKey != null && !isManuallyMuted) listen() else phase = AssistantDictationPhase.Thinking
                    }
                    else -> { silences = 0; submit(spoken) }
                }
            }
            VoiceListener.Result.Silence -> handleSilence()
            is VoiceListener.Result.Failed -> { liveTranscript = ""; phase = AssistantDictationPhase.Failed(result.message) }
        }
    }

    private fun handleSilence() {
        liveTranscript = ""; silences++
        if (!isManuallyMuted && silences < MAXIMUM_SILENCES) listen() else phase = AssistantDictationPhase.Idle
    }

    private fun submit(text: String) {
        if (watcherJob?.isActive == true) return
        val gen = ++turnGen
        liveTranscript = ""; pendingUserText = text; phase = AssistantDictationPhase.Thinking
        watcherJob = scope.launch {
            var before = 0; var watcher: VoiceTurnWatcher? = null
            chat.updates.collect { (messages, busy) ->
                if (gen != turnGen) return@collect
                if (watcher == null) { before = messages.size; watcher = VoiceTurnWatcher(before); chat.send(text); return@collect }
                if (messages.size > before) pendingUserText = ""
                val reply = watcher.observe(messages, busy) as? VoiceTurnWatcher.Result.Reply ?: return@collect
                if (gen != turnGen) return@collect
                watcherJob?.cancel(); watcherJob = null; pendingUserText = ""
                answered(reply.text)
            }
        }
    }

    private fun answered(reply: String) {
        if (!isActive) return
        if (reply.isBlank()) {
            if (!isCapturing) afterSpeech()
            return
        }
        if (isCapturing) { listener.cancel(); resetCapture() }
        listener.restoreAudioNow(); onBeforeSpeak(); phase = AssistantDictationPhase.Speaking
        speakingText = reply
        speaker.speak(reply, speaksWithHermes(), speechRate()) { outcome ->
            if (outcome != ReplySpeaker.Outcome.Stopped) speakingText = ""
            when (outcome) {
                ReplySpeaker.Outcome.Finished -> afterSpeech()
                ReplySpeaker.Outcome.Stopped -> Unit
                is ReplySpeaker.Outcome.Failed -> phase = AssistantDictationPhase.Failed(outcome.message)
            }
        }
    }

    private fun afterSpeech() {
        if (!isActive || isManuallyMuted) phase = AssistantDictationPhase.Idle else { silences = 0; listen() }
    }

    companion object {
        const val MAXIMUM_SILENCES = 3

        fun create(
            context: Context, prefs: VoicePrefs, backend: () -> VoiceBackend?,
            chat: VoiceChatPort, words: () -> List<String> = { emptyList() }, onBeforeSpeak: () -> Unit = {},
            onConfirmationWords: (Any?, String) -> AssistantConfirmationOutcome = { _, _ -> AssistantConfirmationOutcome.NotMatched },
            onBusyChatWords: (String) -> Unit = {},
        ): AssistantDictationController {
            val vl = VoiceListener(context, backend)
            val rs = ReplySpeaker(context, backend)
            var speakerDetached = false
            return AssistantDictationController(
                chat,
                object : AssistantDictationListener {
                    override var onLevel by vl::onLevel
                    override var onPartial by vl::onPartial
                    override var onTranscribing by vl::onTranscribing
                    override var onReady: (() -> Unit)? = null
                        set(value) {
                            field = value
                            vl.onReadyChanged = { ready -> if (ready) value?.invoke() }
                        }
                    override fun listen(engine: DictationEngine, words: List<String>, onResult: (VoiceListener.Result) -> Unit) = vl.listen(engine, words, manual = false, onResult = onResult)
                    override fun restoreAudioNow() = vl.restoreAudioNow()
                    override fun cancel() = vl.cancel()
                    override fun destroy() = vl.destroy()
                },
                object : AssistantReplySpeaker {
                    override fun speak(text: String, useHermes: Boolean, rate: Float, onEnd: (ReplySpeaker.Outcome) -> Unit) {
                        if (!speakerDetached) rs.speak(text = text, useHermes = useHermes, rate = rate, onEnd = onEnd)
                    }
                    override fun stop() { if (!speakerDetached) rs.stop() }
                    override fun shutdown() { if (!speakerDetached) rs.shutdown() }
                    override fun handoff(adopt: (ReplySpeaker) -> Boolean) = !speakerDetached && adopt(rs).also { if (it) speakerDetached = true }
                },
                { prefs.voiceMessageEngine() }, { prefs.speaksWithHermes }, { prefs.readAloudSpeed.rate }, words, onBeforeSpeak,
                onConfirmationWords, onBusyChatWords,
            )
        }
    }
}
