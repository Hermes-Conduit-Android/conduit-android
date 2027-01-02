package app.conduit.android.assistant

import android.content.Context
import androidx.compose.runtime.*
import app.conduit.android.data.VoiceBackend
import app.conduit.android.voice.*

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
    var onHearing: ((Boolean) -> Unit)?
    var onPartial: ((String) -> Unit)?
    var onTranscribing: (() -> Unit)?
    var onReady: ((Boolean) -> Unit)?
    fun listen(engine: DictationEngine, words: List<String>, onResult: (VoiceListener.Result) -> Unit)
    fun finishTurn()
    fun restoreAudioNow()
    fun cancel()
    fun destroy()
}

/**
 * Dictation-first assistant loop: listen for live spoken words, send the turn to Hermes,
 * have [turn] read the reply aloud while auto-muting the mic, then auto-unmute and listen again.
 * [speech] outlives this loop: a reply it holds is kept while the mic is on, and when the keyboard opens.
 */
internal class AssistantDictationController(
    private val chat: VoiceChatPort, private val listener: AssistantDictationListener,
    private val speech: AssistantSpeech, private val turn: AssistantTurn, private val dictationEngine: () -> DictationEngine,
    private val words: () -> List<String> = { emptyList() },
    private val onConfirmationWords: (Any?, String) -> AssistantConfirmationOutcome = { _, _ -> AssistantConfirmationOutcome.NotMatched },
    private val onBusyChatWords: (String) -> Unit = {},
) {
    private var captureGen = 0L
    /** A voice was detected since this capture began. */
    var hasHeardVoice = false
        private set
    private var silences = 0
    /** The person ended this capture themselves, so without words the reply goes on. */
    private var endedByTap = false
    private var confirmationKey: Any? = null
    private var captureConfirmationKey: Any? = null
    private val hasActiveTurn: Boolean get() = turn.isWaiting
    internal val isCapturing: Boolean get() = phase == AssistantDictationPhase.Listening || phase == AssistantDictationPhase.Transcribing

    /** Told after each change of [phase] and of [isListeningReady], for the bubble. */
    var onChange: () -> Unit = {}
    /** The listener already holds this through short pauses between words. */
    var onHearing: (Boolean) -> Unit = {}
    /** Listening out of sight failed, and why. */
    var onAwayFailure: (String) -> Unit = {}

    private var _phase by mutableStateOf<AssistantDictationPhase>(AssistantDictationPhase.Idle)
    var phase: AssistantDictationPhase
        get() = _phase
        private set(value) {
            if (_phase == AssistantDictationPhase.Listening) onHearing(false)
            _phase = value
            onChange()
        }
    var isManuallyMuted by mutableStateOf(false); private set
    var isActive by mutableStateOf(false); private set
    /** Out of sight: the microphone is on only for [talk], while a reply held or on its way carries on. */
    var isAway = false; private set
    var isListeningReady by mutableStateOf(false); private set
    var level by mutableFloatStateOf(0f); private set
    var liveTranscript by mutableStateOf(""); private set
    var pendingUserText by mutableStateOf(""); private set

    val isAutoMuted: Boolean get() = phase == AssistantDictationPhase.Speaking
    val isMicMuted: Boolean get() = isManuallyMuted || phase != AssistantDictationPhase.Listening

    init {
        listener.onLevel = { if (phase == AssistantDictationPhase.Listening) level = it }
        listener.onHearing = { if (phase == AssistantDictationPhase.Listening) { if (it) hasHeardVoice = true; onHearing(it) } }
        listener.onPartial = { if (phase == AssistantDictationPhase.Listening && it.isNotBlank()) liveTranscript = it }
        listener.onTranscribing = { if (phase == AssistantDictationPhase.Listening) { isListeningReady = false; level = 0f; phase = AssistantDictationPhase.Transcribing } }
        listener.onReady = { if (phase == AssistantDictationPhase.Listening) { isListeningReady = it; onChange() } }
    }

    /** Starts listening, unless a reply is still held: then the mic stays off until it ends or the person taps Talk. */
    fun start() {
        if (isActive) return
        activate()
        if (speech.isHeld) phase = AssistantDictationPhase.Speaking else listen()
    }

    private fun activate() {
        isActive = true; isManuallyMuted = false; silences = 0
        speech.onBegin = ::speechBegins; speech.onEnd = ::speechEnded; turn.onOver = ::turnOver
    }

    /** Listens once out of sight, whatever Hermes is doing. The microphone doesn't open again by itself. */
    fun talk() {
        if (!isActive) { activate(); isAway = true } // The keyboard view has no voice loop running.
        if (!isAway || isCapturing) return
        isManuallyMuted = false; capture()
    }

    /** The bubble's Send action. If nothing was said, a reply it interrupted carries on. Dismissing the overlay still cancels. */
    fun finishTalking() {
        if (!isAway || phase != AssistantDictationPhase.Listening || !isListeningReady) return
        endedByTap = true
        listener.finishTurn()
    }

    /** Ends a [talk] that has nothing to send and goes on with the paused reply. */
    fun carryOn() {
        stopTalking()
        // Listening mutes media for a moment after it ends, which would swallow the first words.
        listener.restoreAudioNow()
        speech.resume()
    }

    /** Ends [talk] early. A reply it paused stays paused. */
    fun stopTalking() { if (isAway && isCapturing) { listener.cancel(); resetCapture(); rest() } }

    /** The overlay goes out of sight. A paused reply stays paused. */
    fun leave() {
        if (!isActive || isAway) return
        isAway = true
        if (isCapturing) {
            listener.cancel(); resetCapture()
            if (speech.isHeld || hasActiveTurn) listener.restoreAudioNow()
        }
        rest()
    }

    /** Back in sight. It listens again if it [listens], unless a reply is held or on its way. */
    fun comeBack(listens: Boolean) {
        if (!isActive || !isAway) return
        stopTalking()
        isAway = false; isManuallyMuted = false; silences = 0
        if (!listens || speech.isHeld || (hasActiveTurn && confirmationKey == null)) rest() else listen()
    }

    /** Toggles manual mute. While a reply is held it is the Talk button: it pauses the reply to listen, and stops listening again. */
    fun toggleMic() {
        if (!isActive) return
        when (phase) {
            AssistantDictationPhase.Listening, AssistantDictationPhase.Transcribing -> {
                isManuallyMuted = !speech.isHeld; listener.cancel(); resetCapture(); rest()
            }
            AssistantDictationPhase.Thinking -> {
                isManuallyMuted = !isManuallyMuted
                if (!isManuallyMuted && confirmationKey != null) { silences = 0; listen() }
            }
            AssistantDictationPhase.Speaking, AssistantDictationPhase.Idle, is AssistantDictationPhase.Failed -> { isManuallyMuted = false; silences = 0; listen() }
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
                rest()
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

    /** Tapping the orb pauses or resumes the held reply; while listening it drops the capture and resumes. */
    fun toggleSpeech() {
        if (isCapturing) { listener.cancel(); resetCapture(); rest() }
        // Listening mutes media for a moment after it ends, which would swallow the first words.
        listener.restoreAudioNow()
        speech.togglePause()
    }

    /** Called when outbound prompt staging/sending fails before reaching Hermes. */
    fun onSendFailed() {
        turn.end(); pendingUserText = ""
        if (phase == AssistantDictationPhase.Thinking) { resetCapture(); rest() }
    }

    /** Ends the voice loop. A held reply stays with [speech], and what is still being written of it is read too. */
    fun close() {
        if (!isActive) return
        isActive = false; isAway = false; speech.onBegin = null; speech.onEnd = null; turn.onOver = null
        if (!turn.isReading) turn.end()
        listener.cancel()
        if (speech.isHeld) listener.restoreAudioNow()
        resetCapture(); pendingUserText = ""; phase = AssistantDictationPhase.Idle
    }

    fun release() { close(); listener.destroy() }

    private fun resetCapture() { captureGen++; endedByTap = false; hasHeardVoice = false; isListeningReady = false; level = 0f; liveTranscript = ""; captureConfirmationKey = null }

    /** Where the loop waits with the mic off. */
    private fun rest() {
        phase = when {
            speech.isHeld -> AssistantDictationPhase.Speaking
            hasActiveTurn -> AssistantDictationPhase.Thinking
            else -> AssistantDictationPhase.Idle
        }
    }

    private fun listen() {
        if (isActive && !isAway && !isManuallyMuted) capture()
    }

    private fun capture() {
        // A card can't be read out of sight, so nothing said there answers one.
        speech.pause(); resetCapture(); val gen = captureGen; captureConfirmationKey = confirmationKey.takeUnless { isAway }; phase = AssistantDictationPhase.Listening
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
                        if (speech.isHeld || hasActiveTurn) rest() else afterSpeech()
                    }
                    outcome == AssistantConfirmationOutcome.Stale || (captureKey != null && captureKey != confirmationKey) -> {
                        // The card changed or settled before the answer started; retry without leaking to chat.
                        silences = 0; liveTranscript = ""
                        when {
                            !isManuallyMuted && (confirmationKey != null || !hasActiveTurn) -> listen()
                            else -> rest()
                        }
                    }
                    // Over a reply still being written, or out of sight, new words are a turn of their own.
                    !isAway && hasActiveTurn && (confirmationKey != null || !turn.isReading) -> {
                        silences = 0; liveTranscript = ""
                        onBusyChatWords(spoken)
                        if (confirmationKey != null && !isManuallyMuted) listen() else phase = AssistantDictationPhase.Thinking
                    }
                    else -> { silences = 0; submit(spoken) }
                }
            }
            VoiceListener.Result.Silence -> handleSilence()
            is VoiceListener.Result.Failed -> { liveTranscript = ""; if (speech.isHeld) rest() else phase = AssistantDictationPhase.Failed(result.message); if (isAway) onAwayFailure(result.message) }
        }
    }

    private fun handleSilence() {
        liveTranscript = ""; silences++
        if (isAway && endedByTap) { resetCapture(); rest(); return carryOn() }
        if (speech.isHeld || isAway) rest()
        else if (!isManuallyMuted && silences < MAXIMUM_SILENCES) listen() else phase = AssistantDictationPhase.Idle
    }

    private fun submit(text: String) {
        if (turn.isReading) speech.stop()
        liveTranscript = ""; pendingUserText = text; phase = AssistantDictationPhase.Thinking
        turn.start(send = { chat.send(text) }, orQueue = { onBusyChatWords(text) }, onShown = { pendingUserText = "" })
    }

    private fun speechBegins() {
        if (isAway && isCapturing) return // The person is talking: the activity holds the reply until they are done.
        if (isCapturing) { listener.cancel(); resetCapture() }
        listener.restoreAudioNow(); pendingUserText = ""; phase = AssistantDictationPhase.Speaking
    }

    /** Without a reply to read, or once it was read before the turn was over, the loop goes on here. */
    private fun turnOver(wasRead: Boolean) {
        pendingUserText = ""
        if (isCapturing || speech.isHeld || (wasRead && phase is AssistantDictationPhase.Failed)) return
        afterSpeech()
    }

    private fun speechEnded(outcome: ReplySpeaker.Outcome) {
        if (phase != AssistantDictationPhase.Speaking) return
        when (outcome) {
            // Read as far as it is written: a card can be answered, anything else is waited for.
            ReplySpeaker.Outcome.Finished -> if (hasActiveTurn && (confirmationKey == null || isAway || isManuallyMuted)) rest() else afterSpeech()
            ReplySpeaker.Outcome.Stopped -> rest()
            is ReplySpeaker.Outcome.Failed -> phase = AssistantDictationPhase.Failed(outcome.message)
        }
    }

    private fun afterSpeech() {
        if (!isActive || isAway || isManuallyMuted) phase = AssistantDictationPhase.Idle else { silences = 0; listen() }
    }

    companion object {
        const val MAXIMUM_SILENCES = 3

        fun create(
            context: Context, prefs: VoicePrefs, backend: () -> VoiceBackend?,
            chat: VoiceChatPort, speech: AssistantSpeech, turn: AssistantTurn, words: () -> List<String> = { emptyList() },
            onConfirmationWords: (Any?, String) -> AssistantConfirmationOutcome = { _, _ -> AssistantConfirmationOutcome.NotMatched },
            onBusyChatWords: (String) -> Unit = {},
        ): AssistantDictationController {
            val vl = VoiceListener(context, backend)
            return AssistantDictationController(
                chat,
                object : AssistantDictationListener {
                    override var onLevel by vl::onLevel
                    override var onHearing by vl::onHearing
                    override var onPartial by vl::onPartial
                    override var onTranscribing by vl::onTranscribing
                    override var onReady by vl::onReadyChanged
                    override fun finishTurn() = vl.finishTurn()
                    override fun listen(engine: DictationEngine, words: List<String>, onResult: (VoiceListener.Result) -> Unit) = vl.listen(engine, words, pause = prefs.assistantTurnPause, onResult = onResult)
                    override fun restoreAudioNow() = vl.restoreAudioNow()
                    override fun cancel() = vl.cancel()
                    override fun destroy() = vl.destroy()
                },
                speech, turn, { prefs.voiceMessageEngine() }, words, onConfirmationWords, onBusyChatWords,
            )
        }
    }
}
