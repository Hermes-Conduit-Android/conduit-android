package app.conduit.android.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import android.util.Log
import app.conduit.android.data.VoiceBackend
import app.conduit.android.data.tr
import app.conduit.android.net.dashboardErrorMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Listens for one spoken turn: from the first words until the person pauses.
 * Used by the voice conversation and the wake phrase. Two engines, as in iOS'
 * `DictationEngine`: this phone's recognizer (words in one piece at the
 * pause) or Hermes (the clip is recorded, cut at the pause by a
 * [SpeechDetector], and sent to `/api/audio/transcribe`).
 * Main thread only. **Not built or run:** see the PR.
 */
class VoiceListener(context: Context, private val backend: () -> VoiceBackend?) {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    sealed class Result {
        /** The words of one turn. */
        data class Words(val text: String) : Result()
        /** Nothing was said in time. */
        data object Silence : Result()
        data class Failed(val message: String) : Result()
    }

    /** True from [listen] until its result or [cancel]. */
    var isListening = false
        private set

    /** Called with the microphone level 0…1 while listening. */
    var onLevel: ((Float) -> Unit)? = null

    /** Called when transcription of a recorded clip starts (Hermes engine). */
    var onTranscribing: (() -> Unit)? = null

    /** Called with the words so far while Hermes' live transcription hears them (Hermes engine, `stt.streaming`). */
    var onPartial: ((String) -> Unit)? = null

    /** True while a push-to-talk window is open: only [finishManual] or [cancel] ends it. */
    var isManual = false
        private set

    private var recognizer: SpeechRecognizer? = null
    private var recorder: PcmRecorder? = null
    private var job: Job? = null
    private var done: ((Result) -> Unit)? = null
    private var generation = 0L
    private var liveFeed: LiveFeed? = null
    private val cueSuppressor = SpeechCueSuppressor.forContext(appContext)
    private var restorePending = false
    private val restoreAudioRunnable = Runnable {
        restorePending = false
        cueSuppressor.restore()
    }

    /**
     * [manual] is push to talk: no pause ends the turn, the caller's
     * [finishManual] does, when the button is let go.
     */
    fun listen(engine: DictationEngine, words: List<String>, manual: Boolean = false, onResult: (Result) -> Unit) {
        // Hermes when this phone's recognizer was found not to work here.
        val hasBackend = backend() != null
        val androidUnusable = SpeechRecognizers.androidUnusable()
        val chosen = DictationFallback.engine(engine, hasBackend, androidUnusable)
        Log.i(
            VOICE_LOG_TAG,
            "listen requested=$engine chosen=$chosen manual=$manual androidUnusable=$androidUnusable hasBackend=$hasBackend",
        )
        // Keep cue suppression continuously engaged across back-to-back Android turns so
        // no chime leaks between a silence timeout and the next startListening().
        resetSession(deferAudioRestore = chosen == DictationEngine.Android)
        isListening = true
        isManual = manual
        done = onResult
        val gen = ++generation
        if (chosen == DictationEngine.Hermes) listenHermes(gen, manual) else listenAndroid(gen, words, manual)
    }

    /** Ends a push-to-talk window and transcribes what was said. */
    fun finishManual() {
        if (!isManual || !isListening || job != null) return
        turnReleased = true
        val hermes = backend()
        when {
            recorder != null && hermes != null -> endHermes(generation, hermes)
            recorder != null -> finish(generation, Result.Failed(tr("Connect to Hermes before dictating with Hermes.")))
            recognizer != null -> recognizer?.stopListening()
            else -> finish(
                generation,
                lastPartial.trim().let { if (it.isNotEmpty()) Result.Words(it) else Result.Silence },
                deferAudioRestore = true,
            )
        }
    }

    /** Immediately restores any suppressed audio streams (e.g. before TTS begins speaking). */
    fun restoreAudioNow() {
        handler.removeCallbacks(restoreAudioRunnable)
        restorePending = false
        cueSuppressor.restore()
    }

    fun cancel() {
        // Keep cue suppression through the remote recognition service's cancel/stop chime tail
        // when cancelling an active Android recognizer; restoreAudioNow() restores synchronously.
        resetSession(deferAudioRestore = recognizer != null || restorePending || (isListening && cueSuppressor.isSuppressed))
    }

    /**
     * Tears down all resources. Preserves any in-flight stop/cancel chime-tail restore so
     * disposing the call sheet right after [cancel] never leaks Google's stop earcon.
     */
    fun destroy() {
        resetSession(deferAudioRestore = recognizer != null || restorePending || (isListening && cueSuppressor.isSuppressed))
    }

    private fun destroyRecognizer(): Boolean {
        val current = recognizer ?: return false
        lastDestroyAt = SystemClock.elapsedRealtime()
        recognizer = null
        current.setRecognitionListener(null)
        runCatching { current.cancel() }
        current.destroy()
        return true
    }

    private fun resetSession(deferAudioRestore: Boolean) {
        generation++
        job?.cancel(); job = null
        val hadRecognizer = destroyRecognizer()
        recorder?.cancel(); recorder = null
        liveFeed?.cancel(); liveFeed = null
        val keepSuppressed = (deferAudioRestore || hadRecognizer || restorePending) && cueSuppressor.isSuppressed
        handler.removeCallbacksAndMessages(null)
        readyTimeoutRunnable = null
        restorePending = false
        isListening = false
        isManual = false
        turnReleased = false
        lastPartial = ""
        done = null
        if (keepSuppressed) {
            restorePending = true
            handler.postDelayed(restoreAudioRunnable, CHIME_TAIL_MILLIS)
        } else {
            cueSuppressor.restore()
        }
    }

    private fun finish(gen: Long, result: Result, deferAudioRestore: Boolean = false) {
        if (gen != generation) return
        val callback = done
        resetSession(deferAudioRestore = deferAudioRestore)
        callback?.invoke(result)
    }

    // --- this phone's recognizer ---

    private var makers: List<RecognizerMaker> = emptyList()
    private var makerIndex = 0

    /** A result came this turn: an error now is the person's, not the recognizer's. */
    private var heardWords = false

    /** Latest non-empty partial transcript in case final results drop at turn end. */
    private var lastPartial = ""

    /** One automatic retry if the system speech service is still tearing down the previous turn. */
    private var busyRetried = false

    /** A recognizer wanted its own microphone permission: said if nothing can take the turn. */
    private var permissionFailed = false

    /** A recognizer could not use the microphone: said if nothing can take the turn. */
    private var micFailed = false

    /** When this attempt reached `onReadyForSpeech` (0 until ready), for the immediate-failure window. */
    private var readyForSpeechAt = 0L

    /** When this attempt started, for bind-latency logging. */
    private var attemptStartedAt = 0L

    /** When the last Android recognizer was destroyed, to avoid rebind-before-onDestroy races. */
    private var lastDestroyAt = 0L

    private var readyTimeoutRunnable: Runnable? = null

    /** A push-to-talk window that was let go before its turn ended: recording now would never end. */
    private var turnReleased = false

    /**
     * This phone's recognizers, best first, as dictation tries them: each one's
     * words end the turn, and one that errors before any words gives way to
     * the next. When none is left, Hermes takes the turn.
     */
    private fun listenAndroid(gen: Long, words: List<String>, manual: Boolean) {
        heardWords = false
        lastPartial = ""
        busyRetried = false
        permissionFailed = false
        micFailed = false
        makers = SpeechRecognizers.makers(appContext)
        makerIndex = 0
        val first = makers.firstOrNull()
        if (first == null) {
            noRecognizerLeft(gen)
            return
        }
        handler.removeCallbacks(restoreAudioRunnable)
        restorePending = false
        cueSuppressor.suppress()
        val rebindDelay = (BUSY_RETRY_MILLIS - (SystemClock.elapsedRealtime() - lastDestroyAt)).coerceAtLeast(0L)
        if (lastDestroyAt > 0L && rebindDelay > 0L) {
            handler.postDelayed({ if (gen == generation) startMaker(gen, first, words, manual) }, rebindDelay)
        } else {
            startMaker(gen, first, words, manual)
        }
    }

    private fun cancelReadyTimeout() {
        readyTimeoutRunnable?.let(handler::removeCallbacks)
        readyTimeoutRunnable = null
    }

    private fun startMaker(gen: Long, maker: RecognizerMaker, words: List<String>, manual: Boolean) {
        cancelReadyTimeout()
        readyForSpeechAt = 0L
        attemptStartedAt = SystemClock.elapsedRealtime()
        Log.i(VOICE_LOG_TAG, "maker started index=$makerIndex name=${maker.name} manual=$manual")
        val r = runCatching { maker.make() }.getOrNull()
        if (r == null) {
            if (!tryNextMaker(gen, words, manual, -1)) noRecognizerLeft(gen)
            return
        }
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (gen != generation) return
                cancelReadyTimeout()
                val now = SystemClock.elapsedRealtime()
                readyForSpeechAt = now
                Log.i(VOICE_LOG_TAG, "onReadyForSpeech maker=${maker.name} bindMs=${(now - attemptStartedAt).coerceAtLeast(0L)}")
            }
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) {
                if (gen != generation) return
                onLevel?.invoke(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
            }
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onPartialResults(partialResults: Bundle?) {
                if (gen != generation) return
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull().orEmpty().trim()
                if (partial.isNotEmpty()) {
                    heardWords = true
                    lastPartial = partial
                    onPartial?.invoke(partial)
                }
            }
            override fun onResults(results: Bundle?) {
                if (gen != generation) return
                cancelReadyTimeout()
                heardWords = true
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull().orEmpty().trim()
                    .ifEmpty { lastPartial }
                finish(
                    gen,
                    if (text.isEmpty()) Result.Silence else Result.Words(text),
                    deferAudioRestore = true,
                )
            }
            override fun onError(error: Int) {
                if (gen != generation) return
                cancelReadyTimeout()
                val sinceReadyMs = if (readyForSpeechAt > 0L) (SystemClock.elapsedRealtime() - readyForSpeechAt).coerceAtLeast(0L) else null
                val kind = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> RecognizerFallback.Kind.NoMatchOrTimeout
                    SpeechRecognizer.ERROR_AUDIO -> RecognizerFallback.Kind.Audio
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> RecognizerFallback.Kind.Busy
                    else -> RecognizerFallback.Kind.Other
                }
                val action = RecognizerFallback.action(
                    kind = kind,
                    sinceReadyMs = sinceReadyMs,
                    heardWords = heardWords,
                    busyRetried = busyRetried,
                    turnReleased = turnReleased,
                )
                Log.w(
                    VOICE_LOG_TAG,
                    "onError error=$error action=$action sinceReadyMs=$sinceReadyMs heard=$heardWords released=$turnReleased maker=${maker.name}",
                )
                when (action) {
                    RecognizerFallback.Action.PartialOrSilence -> {
                        val fallback = lastPartial.trim()
                        finish(
                            gen,
                            if (fallback.isNotEmpty()) Result.Words(fallback) else Result.Silence,
                            deferAudioRestore = true,
                        )
                    }
                    RecognizerFallback.Action.RetrySameMaker -> {
                        busyRetried = true
                        destroyRecognizer()
                        handler.postDelayed(
                            {
                                if (gen == generation) {
                                    makers.getOrNull(makerIndex)?.let { startMaker(gen, it, words, manual) }
                                        ?: noRecognizerLeft(gen)
                                }
                            },
                            BUSY_RETRY_MILLIS,
                        )
                    }
                    RecognizerFallback.Action.TryNextMaker -> {
                        // A service that wants its own microphone permission is not the end
                        // here: the next may work, and Hermes needs only the app's.
                        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) permissionFailed = true
                        if (kind == RecognizerFallback.Kind.Audio || kind == RecognizerFallback.Kind.Busy) micFailed = true
                        if (!tryNextMaker(gen, words, manual, error)) noRecognizerLeft(gen)
                    }
                    RecognizerFallback.Action.FailMicrophone ->
                        finish(gen, Result.Failed(tr("The microphone is not available right now.")), deferAudioRestore = true)
                }
            }
        })
        val readyTimeout = Runnable {
            readyTimeoutRunnable = null
            if (gen != generation || readyForSpeechAt > 0L) return@Runnable
            Log.w(VOICE_LOG_TAG, "ready timeout maker=${maker.name}")
            if (turnReleased) {
                val fallback = lastPartial.trim()
                finish(gen, if (fallback.isNotEmpty()) Result.Words(fallback) else Result.Silence, deferAudioRestore = true)
                return@Runnable
            }
            if (!tryNextMaker(gen, words, manual, -1)) noRecognizerLeft(gen)
        }
        readyTimeoutRunnable = readyTimeout
        handler.postDelayed(readyTimeout, READY_TIMEOUT_MILLIS)
        runCatching { r.startListening(intent(words, manual)) }
            .onFailure {
                cancelReadyTimeout()
                if (gen == generation && !tryNextMaker(gen, words, manual, -1)) noRecognizerLeft(gen)
            }
    }

    /** The current recognizer failed before any words: move to this phone's next one. */
    private fun tryNextMaker(gen: Long, words: List<String>, manual: Boolean, error: Int): Boolean {
        if (gen != generation) return true
        cancelReadyTimeout()
        if (error < 0) Log.w(VOICE_LOG_TAG, "${makers.getOrNull(makerIndex)?.name} failed to start")
        if (!SpeechRecognizers.canTryNext(makerIndex, makers.size, heardWords)) return false
        makerIndex++
        busyRetried = false
        destroyRecognizer()
        startMaker(gen, makers[makerIndex], words, manual)
        return true
    }

    /**
     * Every recognizer failed before any words: this turn is recorded for
     * Hermes when it is connected, and later turns go there directly. Only
     * when Hermes cannot take it either is the person told (as before).
     */
    private fun noRecognizerLeft(gen: Long) {
        if (gen != generation) return
        Log.w(
            VOICE_LOG_TAG,
            "noRecognizerLeft heardWords=$heardWords permissionFailed=$permissionFailed micFailed=$micFailed hasBackend=${backend() != null}",
        )
        // Tear down the failing recognizer BEFORE scheduling/restoring audio so any error/cancel earcon stays muted.
        destroyRecognizer()
        if (heardWords) {
            val fallback = lastPartial.trim()
            finish(
                gen,
                if (fallback.isNotEmpty()) Result.Words(fallback) else Result.Failed(tr("Dictation isn't available right now.")),
                deferAudioRestore = true,
            )
            return
        }
        // Transient microphone errors (or offline failures) do not permanently
        // blacklist Android STT for the rest of the process.
        if (!micFailed && backend() != null) SpeechRecognizers.rememberAndroidUnusable()
        if (backend() == null) {
            finish(
                gen,
                Result.Failed(
                    when {
                        permissionFailed ->
                            tr("Dictation needs microphone and speech recognition access. You can allow them in Settings.")
                        micFailed -> tr("The microphone is not available right now.")
                        else -> tr("Dictation isn't available right now.")
                    },
                ),
                deferAudioRestore = true,
            )
            return
        }
        Log.w(VOICE_LOG_TAG, "no recognizer worked: Hermes takes the turn")
        // A hold that was let go ends here: nothing recorded, as its tap produced nothing.
        if (turnReleased) {
            finish(gen, Result.Silence, deferAudioRestore = true)
            return
        }
        if (cueSuppressor.isSuppressed) {
            handler.removeCallbacks(restoreAudioRunnable)
            restorePending = true
            handler.postDelayed(restoreAudioRunnable, CHIME_TAIL_MILLIS)
        }
        listenHermes(gen, isManual)
    }

    private fun intent(words: List<String>, manual: Boolean): Intent =
        SpeechRecognizers.buildIntent(
            context = appContext,
            profile = if (manual) SpeechRecognizerProfile.VoiceTurnManual else SpeechRecognizerProfile.VoiceTurn,
            words = words,
        )

    // --- Hermes' speech to text ---

    /**
     * The recording's slices on their way to Hermes' live transcription
     * socket. The socket opens while the person is already speaking, so
     * slices are held until it is up and then sent in order.
     */
    private inner class LiveFeed(private val gen: Long, hermes: VoiceBackend) {
        private val held = mutableListOf<ByteArray>()
        private var live: HermesLiveTranscription? = null
        private var cancelled = false
        private val opening: Job = scope.launch {
            val opened = try {
                hermes.openLiveTranscription(PcmRecorder.SAMPLE_RATE) { partial ->
                    handler.post { if (gen == generation) onPartial?.invoke(partial) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            synchronized(this@LiveFeed) {
                if (cancelled) { opened?.cancel(); return@launch }
                live = opened
                held.forEach { opened?.push(it) }
                held.clear()
            }
        }

        fun push(chunk: ByteArray) = synchronized(this) {
            val l = live
            if (l != null) l.push(chunk) else if (!cancelled && opening.isActive) held += chunk
        }

        /** The final live transcript, or null (no live socket, or the upload must be used). */
        suspend fun finish(): String? {
            opening.join()
            return synchronized(this) { live }?.finish()
        }

        fun cancel() {
            synchronized(this) { cancelled = true; held.clear(); live?.cancel(); live = null }
            opening.cancel()
        }
    }

    private fun listenHermes(gen: Long, manual: Boolean) {
        Log.i(VOICE_LOG_TAG, "listenHermes start manual=$manual")
        val hermes = backend()
        if (hermes == null) {
            finish(gen, Result.Failed(tr("Connect to Hermes before dictating with Hermes.")))
            return
        }
        val detector = SpeechDetector()
        var last = System.currentTimeMillis()
        val feed = LiveFeed(gen, hermes)
        liveFeed = feed
        val rec = PcmRecorder(
            onLevel = { level ->
                handler.post {
                    if (gen != generation) return@post
                    onLevel?.invoke(level)
                    val now = System.currentTimeMillis()
                    val millis = (now - last).coerceAtLeast(1)
                    last = now
                    if (manual) return@post
                    when (detector.feed(level, millis)) {
                        SpeechDetector.Event.SpeechEnded -> endHermes(gen, hermes)
                        SpeechDetector.Event.NoSpeech -> finish(gen, Result.Silence)
                        else -> Unit
                    }
                }
            },
            onChunk = { chunk -> feed.push(chunk) },
            // Every source opened but none carried audio: say so instead of
            // leaving the screen on "Listening" with a flat level (#220).
            onDeadInput = {
                handler.post { finish(gen, Result.Failed(tr("The microphone opened but isn't sending any audio. Try again, or choose a different microphone mode in Voice settings."))) }
            },
        )
        recorder = rec
        if (!rec.start(onLimit = { handler.post { endHermes(gen, hermes) } })) {
            finish(gen, Result.Failed(tr("The microphone is not available right now.")))
        }
    }

    private fun endHermes(gen: Long, hermes: VoiceBackend) {
        if (gen != generation) return
        val audio = recorder?.stop() ?: return
        recorder = null
        val feed = liveFeed
        liveFeed = null
        onTranscribing?.invoke()
        val dataUrl = HermesSpeech.wavDataUrl(audio, PcmRecorder.SAMPLE_RATE)
        job = scope.launch {
            try {
                // Words heard live come first; an error, an empty result or no answer
                // sends the whole recording to the upload, as iOS does.
                val live = withContext(Dispatchers.Default) { feed?.finish() }
                val text = live ?: withContext(Dispatchers.Default) { hermes.transcribe(dataUrl) }
                finish(gen, if (text.isEmpty()) Result.Silence else Result.Words(text))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finish(gen, Result.Failed(dashboardErrorMessage(e)))
            }
        }
    }

    private companion object {
        /** Keeps suppression through the remote recognition service's stop/cancel earcon tail. */
        const val CHIME_TAIL_MILLIS = 600L
        /** Brief backoff when restarting Classic listening right after a previous recognizer session. */
        const val BUSY_RETRY_MILLIS = 200L
        /** Switch to the next recognizer if one never reaches onReadyForSpeech. */
        const val READY_TIMEOUT_MILLIS = 5_000L
    }
}
