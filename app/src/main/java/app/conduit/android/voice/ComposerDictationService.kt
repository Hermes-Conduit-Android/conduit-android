package app.conduit.android.voice

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.conduit.android.data.VoiceBackend
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.dashboardErrorMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A message for the person when dictation can't start or stops. */
class DictationException(message: String) : Exception(message)

/**
 * The composer's dictate button (iOS `ComposerDictationService`, issues #290,
 * #335). A speech recognizer turns what is said into text in the draft;
 * nothing is sent.
 *
 * - Android's built-in [SpeechRecognizer] runs one utterance with partial
 *   results streaming into the draft and auto-stops cleanly once the user
 *   pauses and the final result arrives (modeled on Kyllene's
 *   `AndroidDeviceDictation`), rather than restarting in an infinite chime loop.
 * - [SpeechCueSuppressor] suppresses Android's start/stop earcons across the
 *   session and stop-earcon tail, and restores audio on every exit path.
 * - Hermes STT records 16 kHz mono WAV via [PcmRecorder] with [SpeechDetector]
 *   auto-stop (3 s trailing silence or 15 s idle) and uploads to `/api/audio/transcribe`.
 *
 * Everything runs on the main thread, as [SpeechRecognizer] requires.
 */
class ComposerDictationService(
    context: Context,
    /** Hermes' speech to text, for the Hermes engine; null when there is no sign-in. */
    private val backend: () -> VoiceBackend? = { null },
) {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cueSuppressor = SpeechCueSuppressor.forContext(appContext)
    private val scheduler = object : DictationScheduler {
        override fun postDelayed(delayMillis: Long, action: () -> Unit): () -> Unit {
            val runnable = Runnable(action)
            if (delayMillis <= 0L) handler.post(runnable) else handler.postDelayed(runnable, delayMillis)
            return { handler.removeCallbacks(runnable) }
        }
    }

    private var hermesRecorder: PcmRecorder? = null
    private var hermesJob: Job? = null
    private var hermesTranscript = DictationTranscript()
    private var hermesGeneration = 0L
    private var hermesProducedText = false
    private var hermesStopped = false
    private var hermesMaxTimer: Runnable? = null

    var isDictating by mutableStateOf(false)
        private set

    /** Permission or the recognizer is still coming up. */
    var isStarting by mutableStateOf(false)
        private set

    /** The microphone is open (listening, not yet stopped). */
    var isCapturing by mutableStateOf(false)
        private set

    /** Words are still on their way after the stop (Hermes STT upload; false for Android recognizer). */
    var isTranscribing by mutableStateOf(false)
        private set

    /** Stopped, and its usual settle has passed: Done may end it. */
    var settleCanEnd by mutableStateOf(false)
        private set

    /** The whole transcript of this dictation so far, each time it changes. */
    var onTranscript: ((String) -> Unit)? = null

    /** Called once the dictation is over, with whether it produced text, then cleared. */
    var onFinish: ((Boolean) -> Unit)? = null

    /** Called when the recognizer gave up mid-dictation, just before [onFinish]. */
    var onFailure: ((String) -> Unit)? = null

    private var startToken = 0L

    private val androidDriver = AndroidDictationDriver(
        cueSuppressor = cueSuppressor,
        scheduler = scheduler,
        onLogWarning = { message -> Log.w("ConduitDictation", message) },
        onTranscriptChanged = { text -> onTranscript?.invoke(text) },
        onStateChanged = { dictating, capturing, settle ->
            isDictating = dictating
            isCapturing = capturing
            settleCanEnd = settle
        },
        onFinished = { produced ->
            val done = onFinish
            clearCallbacks()
            done?.invoke(produced)
        },
        onFailure = { message -> onFailure?.invoke(message) },
        onFallbackToHermes = { takeOverWithHermes() },
        micUnavailableMessage = { tr("The microphone is not available right now.") },
        unavailableMessage = { tr("Dictation isn't available right now.") },
        permissionRequiredMessage = {
            tr("Dictation needs microphone and speech recognition access. You can allow them in Settings.")
        },
    )

    val slotFace: ComposerDictation.SlotFace
        get() = ComposerDictation.slotFace(isCapturing, isStarting, isTranscribing, settleCanEnd)

    /**
     * Reserves a start, synchronously, so a [cancel] that lands before
     * [start] runs still stops it. Null while one is starting or capturing.
     * A dictation still settling its last words ends here.
     */
    fun reserveStart(): Long? {
        if (isStarting || isCapturing || isTranscribing) return null
        if (isDictating) cancel()
        startToken++
        isStarting = true
        return startToken
    }

    /** Starts listening for the start [reserveStart] returned. Throws a [DictationException] for the person. */
    fun start(token: Long, words: List<String>, engine: DictationEngine = DictationEngine.Android) {
        if (startToken != token || isDictating) return
        try {
            // Hermes when this phone's recognizer was found not to work here.
            val chosen = DictationFallback.engine(engine, backend() != null, SpeechRecognizers.androidUnusable())
            if (chosen == DictationEngine.Hermes) {
                androidDriver.restoreAudioNow()
                startHermes()
                return
            }
            val recognizerIntent = SpeechRecognizers.buildIntent(appContext, SpeechRecognizerProfile.Dictation, words)
            val candidateMakers = SpeechRecognizers.makers(appContext).map { maker ->
                DictationRecognizerMaker(maker.name) { callbacks ->
                    val created = maker.make()
                    created.setRecognitionListener(
                        object : RecognitionListener {
                            override fun onReadyForSpeech(params: Bundle?) = callbacks.onReadyForSpeech()
                            override fun onBeginningOfSpeech() = callbacks.onBeginningOfSpeech()
                            override fun onRmsChanged(rmsdB: Float) = Unit
                            override fun onBufferReceived(buffer: ByteArray?) = Unit
                            override fun onEndOfSpeech() = callbacks.onEndOfSpeech()
                            override fun onEvent(eventType: Int, params: Bundle?) = Unit
                            override fun onPartialResults(partialResults: Bundle?) =
                                callbacks.onPartialResult(extractText(partialResults))
                            override fun onResults(results: Bundle?) =
                                callbacks.onFinalResult(extractText(results))
                            override fun onError(error: Int) = callbacks.onError(error)
                        },
                    )
                    object : DictationRecognizer {
                        override fun startListening() = created.startListening(recognizerIntent)
                        override fun stopListening() = created.stopListening()
                        override fun destroy() {
                            created.setRecognitionListener(null)
                            runCatching { created.cancel() }
                            runCatching { created.destroy() }
                        }
                    }
                }
            }
            if (!androidDriver.start(candidateMakers)) {
                if (!takeOverWithHermes()) throw DictationException(tr("Dictation isn't available right now."))
            }
        } catch (e: DictationException) {
            androidDriver.restoreAudioNow()
            clearCallbacks()
            throw e
        } catch (_: Exception) {
            androidDriver.restoreAudioNow()
            clearCallbacks()
            throw DictationException(tr("The microphone is not available right now."))
        } finally {
            if (startToken == token) isStarting = false
        }
    }

    /**
     * Hermes' own speech to text (iOS `HermesDictationRecognizer`): records
     * 16 kHz mono WAV silently via [AudioRecord], auto-stopping after a pause
     * or idle timeout via [SpeechDetector] (as Kyllene does), and uploads to
     * Hermes' `/api/audio/transcribe`.
     */
    private fun startHermes() {
        if (backend() == null) throw DictationException(tr("Connect to Hermes before dictating with Hermes."))
        val gen = ++hermesGeneration
        val detector = SpeechDetector(
            trailingSilenceMillis = HERMES_TRAILING_SILENCE_MILLIS,
            noSpeechTimeoutMillis = HERMES_NO_SPEECH_TIMEOUT_MILLIS,
        )
        var lastLevelAt = System.currentTimeMillis()
        val recorder = PcmRecorder(
            onLevel = { level ->
                handler.post {
                    if (gen != hermesGeneration || hermesStopped || hermesRecorder == null) return@post
                    val now = System.currentTimeMillis()
                    val elapsed = (now - lastLevelAt).coerceAtLeast(1L)
                    lastLevelAt = now
                    when (detector.feed(level, elapsed)) {
                        SpeechDetector.Event.SpeechEnded -> stop()
                        SpeechDetector.Event.NoSpeech -> finishHermes()
                        else -> Unit
                    }
                }
            },
            // Every source opened but none carried audio: end dictation with
            // the reason rather than spinning in "listening" (#220).
            onDeadInput = {
                handler.post {
                    if (gen == hermesGeneration && !hermesStopped) {
                        onFailure?.invoke(tr("The microphone opened but isn't sending any audio. Try again, or choose a different microphone mode in Voice settings."))
                        finishHermes()
                    }
                }
            },
        )
        if (!recorder.start(onLimit = { handler.post { if (gen == hermesGeneration) stop() } })) {
            throw DictationException(tr("The microphone is not available right now."))
        }
        hermesRecorder = recorder
        hermesTranscript = DictationTranscript()
        hermesProducedText = false
        hermesStopped = false
        isCapturing = true
        isTranscribing = false
        settleCanEnd = false
        isDictating = true
        val maxTimer = Runnable { if (hermesGeneration == gen && !hermesStopped) stop() }
        hermesMaxTimer = maxTimer
        handler.postDelayed(maxTimer, AndroidDictationDriver.MAXIMUM_MILLIS)
    }

    /**
     * Hermes records the rest when this phone's recognizer cannot hear it, and
     * the next dictations start there. False when Hermes cannot take it (no
     * sign-in, or the microphone cannot be opened).
     */
    private fun takeOverWithHermes(): Boolean {
        SpeechRecognizers.rememberAndroidUnusable()
        return try {
            startHermes()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun stopHermes(recorder: PcmRecorder) {
        hermesStopped = true
        clearHermesMaxTimer()
        isCapturing = false
        hermesRecorder = null
        val gen = hermesGeneration
        val audio = recorder.stop()
        val hermes = backend()
        // Under a third of a second is a mis-tap, not speech.
        if (hermes == null || audio.size < MINIMUM_CLIP_BYTES) {
            finishHermes()
            return
        }
        isTranscribing = true
        val dataUrl = HermesSpeech.wavDataUrl(audio, PcmRecorder.SAMPLE_RATE)
        hermesJob = scope.launch {
            try {
                val text = withContext(Dispatchers.Default) { hermes.transcribe(dataUrl) }
                if (hermesGeneration != gen) return@launch
                if (text.isNotEmpty()) {
                    hermesTranscript.receive(text, endsUtterance = true)
                    hermesProducedText = true
                    onTranscript?.invoke(hermesTranscript.text)
                }
                finishHermes()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (hermesGeneration != gen) return@launch
                onFailure?.invoke(trf("Hermes couldn't transcribe that: %s", dashboardErrorMessage(e)))
                finishHermes()
            }
        }
    }

    private fun finishHermes() {
        hermesGeneration++
        clearHermesMaxTimer()
        hermesRecorder?.cancel()
        hermesRecorder = null
        hermesJob?.cancel()
        hermesJob = null
        hermesStopped = true
        isCapturing = false
        isTranscribing = false
        settleCanEnd = false
        isDictating = false
        val done = onFinish
        val produced = hermesProducedText
        clearCallbacks()
        done?.invoke(produced)
    }

    private fun clearHermesMaxTimer() {
        hermesMaxTimer?.let(handler::removeCallbacks)
        hermesMaxTimer = null
    }

    /** The person tapped Stop: the words so far stay, and its last ones settle in. */
    fun stop() {
        if (!isDictating) return
        hermesRecorder?.let {
            if (!hermesStopped) stopHermes(it)
            return
        }
        if (androidDriver.isDictating) {
            androidDriver.stop()
        }
    }

    /** The person typed or replaced the draft: a dictation ends there, keeping its words. */
    fun yieldToTyping() {
        if (isTranscribing) return
        if (isDictating || isStarting) cancel()
    }

    /** Ends it now (the composer went away or was disabled), keeping any stop-earcon tail intact. */
    fun cancel() {
        startToken++
        isStarting = false
        if (hermesRecorder != null || hermesJob != null || isTranscribing) {
            finishHermes()
            androidDriver.restoreAudioNow()
            return
        }
        if (androidDriver.isDictating) {
            androidDriver.cancel()
        } else {
            clearCallbacks()
        }
    }

    /** Tears down all active/pending work while allowing any in-flight stop-earcon tail to finish silently. */
    fun destroy() {
        cancel()
    }

    /** Immediately restores any suppressed audio streams (e.g. before TTS playback). */
    fun restoreAudioNow() {
        androidDriver.restoreAudioNow()
    }

    /** A tap on Send's Stop, or Return in its place. */
    fun tapSlot() {
        when (ComposerDictation.slotTap(slotFace)) {
            ComposerDictation.Tap.Stop -> stop()
            ComposerDictation.Tap.CancelStart -> cancel()
            else -> Unit
        }
    }

    private fun clearCallbacks() {
        onTranscript = null
        onFinish = null
        onFailure = null
    }

    private companion object {
        /** Generous pause before Hermes composer dictation auto-stops and transcribes (matches Kyllene). */
        const val HERMES_TRAILING_SILENCE_MILLIS = 3_000L
        /** Idle timeout with no speech in Hermes composer dictation (matches Kyllene). */
        const val HERMES_NO_SPEECH_TIMEOUT_MILLIS = 15_000L
        /** 0.3 s of 16 kHz 16-bit mono. */
        const val MINIMUM_CLIP_BYTES = 16_000 * 2 * 3 / 10

        fun extractText(results: Bundle?): String =
            results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
    }
}
