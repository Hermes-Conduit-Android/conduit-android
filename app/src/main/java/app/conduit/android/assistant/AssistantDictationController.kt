package app.conduit.android.assistant

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.conduit.android.data.VoiceBackend
import app.conduit.android.voice.DictationEngine
import app.conduit.android.voice.ReplySpeaker
import app.conduit.android.voice.VoiceChatPort
import app.conduit.android.voice.VoiceListener
import app.conduit.android.voice.VoicePrefs
import app.conduit.android.voice.VoiceTurnWatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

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
}

private class RealDictationListener(private val delegate: VoiceListener) : AssistantDictationListener {
    override var onLevel: ((Float) -> Unit)?
        get() = delegate.onLevel
        set(value) { delegate.onLevel = value }
    override var onPartial: ((String) -> Unit)?
        get() = delegate.onPartial
        set(value) { delegate.onPartial = value }
    override var onTranscribing: (() -> Unit)?
        get() = delegate.onTranscribing
        set(value) { delegate.onTranscribing = value }
    override var onReady: (() -> Unit)?
        get() = delegate.onReady
        set(value) { delegate.onReady = value }
    override fun listen(engine: DictationEngine, words: List<String>, onResult: (VoiceListener.Result) -> Unit) =
        delegate.listen(engine, words, manual = false, onResult = onResult)
    override fun restoreAudioNow() = delegate.restoreAudioNow()
    override fun cancel() = delegate.cancel()
    override fun destroy() = delegate.destroy()
}

private class RealReplySpeaker(private val delegate: ReplySpeaker) : AssistantReplySpeaker {
    override fun speak(text: String, useHermes: Boolean, rate: Float, onEnd: (ReplySpeaker.Outcome) -> Unit) =
        delegate.speak(text = text, useHermes = useHermes, rate = rate, onEnd = onEnd)
    override fun stop() = delegate.stop()
    override fun shutdown() = delegate.shutdown()
}

/**
 * Dictation-first assistant loop: listen for live spoken words, send the turn to Hermes,
 * read the reply aloud while auto-muting the mic, then auto-unmute and listen again.
 */
internal class AssistantDictationController(
    private val chat: VoiceChatPort,
    private val listener: AssistantDictationListener,
    private val speaker: AssistantReplySpeaker,
    private val dictationEngine: () -> DictationEngine,
    private val speaksWithHermes: () -> Boolean,
    private val speechRate: () -> Float,
    private val words: () -> List<String> = { emptyList() },
    private val onBeforeSpeak: () -> Unit = {},
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var watcherJob: Job? = null
    private var turnGeneration = 0L
    private var silences = 0

    var phase: AssistantDictationPhase by mutableStateOf(AssistantDictationPhase.Idle)
        private set
    var isManuallyMuted: Boolean by mutableStateOf(false)
        private set
    var isActive: Boolean by mutableStateOf(false)
        private set
    var isListeningReady: Boolean by mutableStateOf(false)
        private set
    var level: Float by mutableFloatStateOf(0f)
        private set
    /** Live words currently being heard before the turn submits. */
    var liveTranscript: String by mutableStateOf("")
        private set
    /** Spoken turn held briefly while [chat] stages/appends the outgoing user message. */
    var pendingUserText: String by mutableStateOf("")
        private set

    /** True while Hermes is reading its reply aloud and the microphone is auto-muted. */
    val isAutoMuted: Boolean get() = phase == AssistantDictationPhase.Speaking

    /** True whenever the microphone is not actively capturing speech. */
    val isMicMuted: Boolean get() = isManuallyMuted || phase != AssistantDictationPhase.Listening

    init {
        listener.onLevel = { if (phase == AssistantDictationPhase.Listening) level = it }
        listener.onPartial = { partial ->
            if (phase == AssistantDictationPhase.Listening && partial.isNotBlank()) {
                liveTranscript = partial
            }
        }
        listener.onTranscribing = {
            if (phase == AssistantDictationPhase.Listening) {
                isListeningReady = false
                level = 0f
                phase = AssistantDictationPhase.Transcribing
            }
        }
        listener.onReady = {
            if (phase == AssistantDictationPhase.Listening) {
                isListeningReady = true
            }
        }
    }

    fun start() {
        if (isActive) return
        isActive = true
        isManuallyMuted = false
        silences = 0
        listen()
    }

    /** Toggles manual mute; tapping while Hermes speaks interrupts speech and listens immediately. */
    fun toggleMic() {
        if (!isActive) return
        when (phase) {
            AssistantDictationPhase.Listening,
            AssistantDictationPhase.Transcribing,
            -> {
                isManuallyMuted = true
                isListeningReady = false
                listener.cancel()
                level = 0f
                liveTranscript = ""
                phase = AssistantDictationPhase.Idle
            }
            AssistantDictationPhase.Thinking -> {
                isManuallyMuted = !isManuallyMuted
            }
            AssistantDictationPhase.Speaking -> interruptSpeech()
            AssistantDictationPhase.Idle,
            is AssistantDictationPhase.Failed,
            -> {
                isManuallyMuted = false
                silences = 0
                listen()
            }
        }
    }

    /** Tapping the orb while Hermes speaks stops playback and starts listening right away. */
    fun interruptSpeech() {
        if (!isActive || phase != AssistantDictationPhase.Speaking) return
        isManuallyMuted = false
        speaker.stop()
        silences = 0
        listen()
    }

    /** Called when outbound prompt staging/sending fails before reaching Hermes. */
    fun onSendFailed() {
        turnGeneration++
        watcherJob?.cancel()
        watcherJob = null
        isListeningReady = false
        pendingUserText = ""
        liveTranscript = ""
        level = 0f
        if (phase == AssistantDictationPhase.Thinking) {
            phase = AssistantDictationPhase.Idle
        }
    }

    fun close() {
        isActive = false
        turnGeneration++
        watcherJob?.cancel()
        watcherJob = null
        isListeningReady = false
        listener.cancel()
        speaker.stop()
        level = 0f
        liveTranscript = ""
        pendingUserText = ""
        phase = AssistantDictationPhase.Idle
    }

    fun release() {
        close()
        listener.destroy()
        speaker.shutdown()
        scope.cancel()
    }

    private fun listen() {
        if (!isActive || isManuallyMuted) return
        speaker.stop()
        isListeningReady = false
        level = 0f
        liveTranscript = ""
        phase = AssistantDictationPhase.Listening
        listener.listen(dictationEngine(), words()) { result -> handleResult(result) }
    }

    private fun handleResult(result: VoiceListener.Result) {
        level = 0f
        isListeningReady = false
        if (!isActive || phase == AssistantDictationPhase.Thinking || phase == AssistantDictationPhase.Speaking) return
        when (result) {
            is VoiceListener.Result.Words -> {
                val text = result.text.trim()
                if (text.isEmpty()) {
                    handleSilence()
                } else {
                    silences = 0
                    submit(text)
                }
            }
            VoiceListener.Result.Silence -> handleSilence()
            is VoiceListener.Result.Failed -> {
                liveTranscript = ""
                phase = AssistantDictationPhase.Failed(result.message)
            }
        }
    }

    private fun handleSilence() {
        liveTranscript = ""
        silences++
        if (!isManuallyMuted && silences < MAXIMUM_SILENCES) {
            listen()
        } else {
            phase = AssistantDictationPhase.Idle
        }
    }

    private fun submit(text: String) {
        if (watcherJob?.isActive == true) return
        val gen = ++turnGeneration
        liveTranscript = ""
        pendingUserText = text
        phase = AssistantDictationPhase.Thinking
        watcherJob = scope.launch {
            var before = 0
            var watcher: VoiceTurnWatcher? = null
            chat.updates.collect { (messages, busy) ->
                if (gen != turnGeneration) return@collect
                if (watcher == null) {
                    before = messages.size
                    watcher = VoiceTurnWatcher(before)
                    chat.send(text)
                    return@collect
                }
                if (messages.size > before) pendingUserText = ""
                val reply = watcher.observe(messages, busy) as? VoiceTurnWatcher.Result.Reply ?: return@collect
                if (gen != turnGeneration) return@collect
                watcherJob?.cancel()
                watcherJob = null
                pendingUserText = ""
                answered(reply.text)
            }
        }
    }

    private fun answered(reply: String) {
        if (!isActive) return
        if (reply.isBlank()) {
            afterSpeech()
            return
        }
        listener.restoreAudioNow()
        onBeforeSpeak()
        phase = AssistantDictationPhase.Speaking
        speaker.speak(
            text = reply,
            useHermes = speaksWithHermes(),
            rate = speechRate(),
            onEnd = { outcome ->
                when (outcome) {
                    ReplySpeaker.Outcome.Finished -> afterSpeech()
                    ReplySpeaker.Outcome.Stopped -> Unit
                    is ReplySpeaker.Outcome.Failed -> phase = AssistantDictationPhase.Failed(outcome.message)
                }
            },
        )
    }

    private fun afterSpeech() {
        if (!isActive || isManuallyMuted) {
            phase = AssistantDictationPhase.Idle
            return
        }
        silences = 0
        listen()
    }

    companion object {
        const val MAXIMUM_SILENCES = 3

        fun create(
            context: Context,
            prefs: VoicePrefs,
            backend: () -> VoiceBackend?,
            chat: VoiceChatPort,
            words: () -> List<String> = { emptyList() },
            onBeforeSpeak: () -> Unit = {},
        ): AssistantDictationController = AssistantDictationController(
            chat = chat,
            listener = RealDictationListener(VoiceListener(context, backend)),
            speaker = RealReplySpeaker(ReplySpeaker(context, backend)),
            dictationEngine = { prefs.voiceMessageEngine() },
            speaksWithHermes = { prefs.speaksWithHermes },
            speechRate = { prefs.readAloudSpeed.rate },
            words = words,
            onBeforeSpeak = onBeforeSpeak,
        )
    }
}
