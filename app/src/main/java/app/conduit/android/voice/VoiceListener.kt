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
class VoiceListener(
    context: Context,
    private val backend: () -> VoiceBackend?,
    private val preferCommunication: () -> Boolean = { false },
) {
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

    /** Called while waiting for the transcript after capture ends. */
    var onTranscribing: (() -> Unit)? = null

    /** Called with the words so far while Android or Hermes live transcription hears them. */
    var onPartial: ((String) -> Unit)? = null

    /** Called when the microphone / speech recognizer readiness changes. */
    var onReadyChanged: ((Boolean) -> Unit)? = null

    /** True while a push-to-talk window is open: only [finishManual] or [cancel] ends it. */
    var isManual = false
        private set

    private var recognizer: SpeechRecognizer? = null
    private var recorder: PcmRecorder? = null
    private var hasSpeechForSend = false
    private var job: Job? = null
    private var done: ((Result) -> Unit)? = null
    private var generation = 0L
    private var liveFeed: HermesLiveFeed? = null
    private var activeCustomWords: List<String> = emptyList()

    /** Whether a voice was heard within the last moment, not just an open microphone. */
    var onHearing: ((Boolean) -> Unit)? = null
    private var hearing = false
    /** Between Android's start and end of speech: it need not report any words in that time. */
    private var speaking = false

    /** The pause that ends this turn when the person chose a longer one than the engine's own. */
    private var longPauseMillis: Long? = null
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
    fun listen(
        engine: DictationEngine,
        words: List<String>,
        manual: Boolean = false,
        pause: TurnPause = TurnPause.Standard,
        onResult: (Result) -> Unit,
    ) {
        // Hermes when this phone's recognizer was found not to work here.
        val hasBackend = backend() != null
        val androidUnusable = SpeechRecognizers.androidUnusable()
        val chosen = DictationFallback.engine(engine, hasBackend, androidUnusable)
        Log.i(
            VOICE_LOG_TAG,
            "listen requested=$engine chosen=$chosen manual=$manual pause=$pause androidUnusable=$androidUnusable hasBackend=$hasBackend",
        )
        // Keep cue suppression continuously engaged across back-to-back Android turns so
        // no chime leaks between a silence timeout and the next startListening().
        resetSession(deferAudioRestore = chosen == DictationEngine.Android)
        isListening = true
        isManual = manual
        activeCustomWords = words
        longPauseMillis = pause.silenceMillis.takeUnless { manual }
        done = onResult
        val gen = ++generation
        if (chosen == DictationEngine.Hermes) listenHermes(gen, manual) else listenAndroid(gen, words, manual)
    }

    /** Ends a push-to-talk window and transcribes what was said after a brief release tail. */
    fun finishManual() {
        if (isManual) releaseTurn()
    }

    /** Finish a hands-free turn without cancelling the pending transcript. */
    fun finishTurn() {
        if (!isManual) releaseTurn()
    }

    private fun releaseTurn() {
        if (!isListening || job != null || turnReleased) return
        if (!isManual && recorder != null && !hasSpeechForSend && lastEmittedPartial.isEmpty()) {
            return finish(generation, Result.Silence)
        }
        turnReleased = true
        val gen = generation
        handler.postDelayed({
            if (gen != generation || !isListening || job != null) return@postDelayed
            val hermes = backend()
            when {
                recorder != null && hermes != null -> endHermes(gen, hermes)
                recorder != null -> finish(gen, Result.Failed(tr("Connect to Hermes before dictating with Hermes.")))
                recognizer != null -> {
                    manualStopped = true
                    cancelTurnTimers()
                    runCatching { recognizer?.stopListening() }
                    scheduleSettle(gen, MANUAL_SETTLE_MILLIS)
                    if (!isManual) onTranscribing?.invoke()
                }
                else -> finishTranscriptOrSilence(gen)
            }
        }, if (recorder != null || isManual) MANUAL_RELEASE_TAIL_MILLIS else 0)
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
        // resetSession already folds in a live recognizer and a pending restore.
        resetSession(deferAudioRestore = isListening)
    }

    /**
     * Tears down all resources. Preserves any in-flight stop/cancel chime-tail restore so
     * disposing the call sheet right after [cancel] never leaks Google's stop earcon.
     */
    fun destroy() = cancel()

    private fun destroyRecognizer(): Boolean {
        val current = recognizer ?: return false
        cancelTurnTimers()
        reportReady(false)
        stopHearing()
        lastDestroyAt = SystemClock.elapsedRealtime()
        recognizer = null
        current.setRecognitionListener(null); runCatching { current.cancel() }; runCatching { current.destroy() }
        return true
    }

    private fun resetSession(deferAudioRestore: Boolean) {
        generation++
        stopHearing()
        job?.cancel(); job = null
        val hadRecognizer = destroyRecognizer()
        recorder?.cancel(); recorder = null
        hasSpeechForSend = false
        liveFeed?.cancel(); liveFeed = null
        val keepSuppressed = (deferAudioRestore || hadRecognizer || restorePending) && cueSuppressor.isSuppressed
        handler.removeCallbacksAndMessages(null)
        settleRunnable = null
        idleStopRunnable = null
        settleDeadlineMs = 0L
        lastEmittedPartial = ""
        restorePending = false
        isListening = false
        isManual = false
        turnReleased = false
        manualStopped = false
        if (readyReported) {
            readyReported = false
            onReadyChanged?.invoke(false)
        }
        transcript = DictationTranscript()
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

    /** Accumulated segments and latest partial transcript for this turn. */
    private var transcript = DictationTranscript()

    private var lastEmittedPartial = ""
    private var settleRunnable: Runnable? = null
    private var idleStopRunnable: Runnable? = null
    private var settleDeadlineMs = 0L

    /** Formats any unfinalized trailing partial text before delivering a completed Android turn. */
    private fun formattedTurnTranscript(): String {
        transcript.formatCurrent { DictationFormatter.format(it, activeCustomWords) }
        return transcript.text.trim()
    }

    private fun finishTranscriptOrSilence(gen: Long) {
        val text = formattedTurnTranscript()
        finish(gen, if (text.isNotEmpty()) Result.Words(text) else Result.Silence, deferAudioRestore = true)
    }

    private fun sinceReadyMs(): Long? =
        readyForSpeechAt.takeIf { it > 0L }?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) }

    private fun cancelTurnTimers() {
        settleRunnable?.let(handler::removeCallbacks); settleRunnable = null; settleDeadlineMs = 0L
        idleStopRunnable?.let(handler::removeCallbacks); idleStopRunnable = null
    }

    private fun emitPartialIfChanged(): Boolean {
        val current = transcript.text.trim()
        if (current.isEmpty() || current == lastEmittedPartial) return false
        lastEmittedPartial = current
        onPartial?.invoke(current)
        return true
    }

    private fun scheduleSettle(gen: Long, delayMillis: Long, bounded: Boolean = false) {
        settleRunnable?.let(handler::removeCallbacks)
        val now = SystemClock.elapsedRealtime()
        val effectiveDelay = if (bounded) {
            if (settleDeadlineMs == 0L) settleDeadlineMs = now + MAX_SETTLE_MILLIS
            minOf(delayMillis, (settleDeadlineMs - now).coerceAtLeast(0L))
        } else delayMillis
        val runnable = Runnable {
            settleRunnable = null; settleDeadlineMs = 0L
            if (gen == generation && isListening) finishTranscriptOrSilence(gen)
        }
        settleRunnable = runnable
        handler.postDelayed(runnable, effectiveDelay)
    }

    private fun stopAndSettle(gen: Long, delayMillis: Long) {
        idleStopRunnable?.let(handler::removeCallbacks); idleStopRunnable = null
        runCatching { recognizer?.stopListening() }
        scheduleSettle(gen, delayMillis, bounded = true)
    }

    private fun resetIdleStop(gen: Long, delay: Long = longPauseMillis ?: PARTIAL_IDLE_STOP_MILLIS) {
        idleStopRunnable?.let(handler::removeCallbacks)
        val runnable = Runnable {
            idleStopRunnable = null
            if (gen == generation && isListening && !isManual) {
                turnReleased = true
                stopAndSettle(gen, END_OF_SPEECH_SETTLE_MILLIS)
            }
        }
        idleStopRunnable = runnable
        handler.postDelayed(runnable, delay)
    }

    /**
     * The recognizer ended. With a longer pause it may do so too soon, whatever it was
     * asked for: then the words are kept and it starts again, until the pause ends the
     * turn. False without a longer pause, or without partial words to time it from.
     */
    private fun endedDuringLongPause(gen: Long): Boolean {
        stopHearing()
        when {
            longPauseMillis == null || lastEmittedPartial.isEmpty() || turnReleased -> return false
            settleRunnable != null -> finishTranscriptOrSilence(gen)
            idleStopRunnable == null -> return false
            else -> {
                Log.i(VOICE_LOG_TAG, "recognizer ended during the pause: listening again")
                transcript.receiveSegment(DictationFormatter.format(transcript.current, activeCustomWords))
                handler.removeCallbacks(listenAgainRunnable)
                handler.postDelayed(listenAgainRunnable, BUSY_RETRY_MILLIS)
            }
        }
        return true
    }

    /** One for all, and with a cancel first: a second or late error must not start a session over an open one. */
    private val listenAgainRunnable = Runnable {
        // If it can't start, the pause still ends the turn with the words so far.
        if (!turnReleased && settleRunnable == null) runCatching {
            attemptStartedAt = SystemClock.elapsedRealtime()
            recognizer?.cancel()
            recognizer?.startListening(intent(activeCustomWords, manual = false))
        }
    }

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

    /** The person or the silence timer ended the turn. Do not start another recognizer. */
    private var turnReleased = false
    private var manualStopped = false
    private var readyReported = false

    /** A missing callback must not leave the listening indicator pulsing. */
    private val hearingEnds = Runnable {
        if (hearing) {
            hearing = false
            onHearing?.invoke(false)
        }
    }

    private fun reportVoice(holdMillis: Long) {
        handler.removeCallbacks(hearingEnds)
        handler.postDelayed(hearingEnds, holdMillis)
        if (hearing) return
        hearing = true
        onHearing?.invoke(true)
    }

    private fun stopHearing() {
        handler.removeCallbacks(hearingEnds)
        speaking = false
        hearingEnds.run()
    }

    private fun reportReady(ready: Boolean) {
        if (readyReported == ready) return
        readyReported = ready
        onReadyChanged?.invoke(ready)
    }

    /**
     * This phone's recognizers, best first, as dictation tries them: each one's
     * words end the turn, and one that errors before any words gives way to
     * the next. When none is left, Hermes takes the turn.
     */
    private fun listenAndroid(gen: Long, words: List<String>, manual: Boolean) {
        heardWords = false
        transcript = DictationTranscript()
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
        val rebindDelay = if (lastDestroyAt > 0L) (BUSY_RETRY_MILLIS - (SystemClock.elapsedRealtime() - lastDestroyAt)).coerceAtLeast(0L) else 0L
        if (rebindDelay > 0L) handler.postDelayed({ if (gen == generation) startMaker(gen, first, words, manual) }, rebindDelay)
        else startMaker(gen, first, words, manual)
    }

    private fun startMaker(gen: Long, maker: RecognizerMaker, words: List<String>, manual: Boolean) {
        cancelTurnTimers()
        readyForSpeechAt = 0L
        reportReady(false)
        attemptStartedAt = SystemClock.elapsedRealtime()
        Log.i(VOICE_LOG_TAG, "maker started index=$makerIndex name=${maker.name} manual=$manual")
        val r = runCatching { maker.make() }.getOrNull()
        if (r == null) {
            if (!tryNextMaker(gen, words, manual, -1)) noRecognizerLeft(gen)
            return
        }
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            private val stale get() = gen != generation || recognizer !== r
            private var lastRms = 0f

            // A final-only recognizer may never send words until asked to stop.
            // A changing voice can keep it open for as long as the person talks.
            private fun voiceActivity() {
                if (!manual && !heardWords && !turnReleased && settleRunnable == null) {
                    resetIdleStop(gen, SpeechDetector.NO_SPEECH_TIMEOUT_MILLIS)
                }
                reportVoice(3_500)
            }

            override fun onReadyForSpeech(params: Bundle?) {
                if (stale) return
                val now = SystemClock.elapsedRealtime()
                if (!manual && !heardWords && idleStopRunnable == null && settleRunnable == null) {
                    resetIdleStop(gen, SpeechDetector.NO_SPEECH_TIMEOUT_MILLIS)
                }
                readyForSpeechAt = now
                Log.i(VOICE_LOG_TAG, "onReadyForSpeech maker=${maker.name} bindMs=${(now - attemptStartedAt).coerceAtLeast(0L)}")
                reportReady(true)
            }
            override fun onBeginningOfSpeech() {
                if (stale || speaking) return
                reportReady(true)
                if (readyForSpeechAt == 0L) readyForSpeechAt = SystemClock.elapsedRealtime()
                speaking = true
                voiceActivity()
            }
            override fun onRmsChanged(rmsdB: Float) {
                if (stale) return
                onLevel?.invoke(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
                if (speaking && kotlin.math.abs(rmsdB - lastRms) >= 3f) {
                    lastRms = rmsdB
                    if (rmsdB > 0f) voiceActivity()
                }
            }
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() {
                if (stale) return
                stopHearing()
                if (manual || !heardWords || longPauseMillis != null) return
                idleStopRunnable?.let(handler::removeCallbacks); idleStopRunnable = null
                scheduleSettle(gen, END_OF_SPEECH_SETTLE_MILLIS, bounded = true)
            }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onPartialResults(partialResults: Bundle?) {
                if (stale) return
                val partial = SpeechRecognizers.extractPartialText(partialResults)
                if (partial.isNotEmpty()) {
                    reportReady(true)
                    reportVoice(RECOGNIZER_HEARING_HOLD_MILLIS)
                    heardWords = true
                    transcript.receive(partial, endsUtterance = false)
                    if (emitPartialIfChanged() && !manual) {
                        if (settleRunnable != null) scheduleSettle(gen, POST_PARTIAL_SETTLE_MILLIS, bounded = true)
                        else resetIdleStop(gen)
                    }
                }
            }
            override fun onSegmentResults(segmentResults: Bundle) {
                if (stale) return
                val segment = SpeechRecognizers.extractFinalText(segmentResults)
                if (segment.isNotEmpty()) {
                    reportReady(true)
                    heardWords = true
                    transcript.receiveSegment(DictationFormatter.format(segment, words))
                    emitPartialIfChanged()
                    if (manualStopped) scheduleSettle(gen, POST_SEGMENT_SETTLE_MILLIS)
                    else if (longPauseMillis != null && settleRunnable == null) resetIdleStop(gen)
                    else if (!manual) stopAndSettle(gen, POST_SEGMENT_SETTLE_MILLIS)
                }
            }
            override fun onEndOfSegmentedSession() {
                if (stale || endedDuringLongPause(gen)) return
                val action = RecognizerFallback.action(
                    RecognizerFallback.Kind.NoMatchOrTimeout,
                    sinceReadyMs(),
                    heardWords,
                    turnReleased = turnReleased,
                )
                if (action == RecognizerFallback.Action.TryNextMaker) {
                    if (!tryNextMaker(gen, words, manual, 0)) noRecognizerLeft(gen)
                } else {
                    finishTranscriptOrSilence(gen)
                }
            }
            override fun onResults(results: Bundle?) {
                if (stale) return
                heardWords = true
                val finalText = SpeechRecognizers.extractFinalText(results)
                if (finalText.isNotEmpty()) {
                    transcript.receive(DictationFormatter.format(finalText, words), endsUtterance = true)
                }
                if (!endedDuringLongPause(gen)) finishTranscriptOrSilence(gen)
            }
            override fun onError(error: Int) {
                if (stale || endedDuringLongPause(gen)) return
                val sinceReadyMs = sinceReadyMs()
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
                    RecognizerFallback.Action.PartialOrSilence -> finishTranscriptOrSilence(gen)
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
        // Stale timers stand down: a newer maker (recognizer !== r), a ready or heard word, or a new turn disarms them.
        handler.postDelayed(
            {
                if (gen != generation || recognizer !== r || readyForSpeechAt > 0L || heardWords) return@postDelayed
                Log.w(VOICE_LOG_TAG, "ready timeout maker=${maker.name}")
                if (turnReleased) {
                    finishTranscriptOrSilence(gen)
                } else if (!tryNextMaker(gen, words, manual, 0)) {
                    noRecognizerLeft(gen)
                }
            },
            READY_TIMEOUT_MILLIS,
        )
        runCatching { r.startListening(intent(words, manual)) }
            .onFailure { if (!tryNextMaker(gen, words, manual, -1)) noRecognizerLeft(gen) }
    }

    /** The current recognizer failed before any words: move to this phone's next one. */
    private fun tryNextMaker(gen: Long, words: List<String>, manual: Boolean, error: Int): Boolean {
        if (gen != generation) return true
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
            val fallback = formattedTurnTranscript()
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
            // Longer than the pause itself, so that the timer here ends the turn, not the recognizer.
            silenceMillis = longPauseMillis?.plus(RECOGNIZER_PAUSE_MARGIN_MILLIS),
        )

    // --- Hermes' speech to text ---

    private fun listenHermes(gen: Long, manual: Boolean) {
        val callAudio = preferCommunication()
        Log.i(VOICE_LOG_TAG, "listenHermes start manual=$manual preferCommunication=$callAudio")
        val hermes = backend()
        if (hermes == null) {
            finish(gen, Result.Failed(tr("Connect to Hermes before dictating with Hermes.")))
            return
        }
        val detector = SpeechDetector(trailingSilenceMillis = longPauseMillis ?: HERMES_TURN_TRAILING_SILENCE_MILLIS)
        var last = SystemClock.elapsedRealtime()
        var lastClearPitch = -1_000L
        fun deadInput() {
            if (gen != generation || recorder == null) return
            // A released turn already has something to send, and its tail would upload it anyway.
            val heard = detector.isSpeaking || turnReleased
            if (heard && (!manual || turnReleased)) endHermes(gen, hermes)
            else finish(gen, Result.Failed(tr("The microphone opened but isn't sending any audio. Try again, or choose a different microphone mode in Voice settings.")))
        }
        // A disconnected stream can no longer report progress. Let the
        // microphone time the remaining speech for the upload instead.
        val idleWords = Runnable { if (liveFeed?.receiving == true) endHermes(gen, hermes) }
        val feed = HermesLiveFeed(scope, hermes, PcmRecorder.SAMPLE_RATE) { partial ->
            handler.post {
                if (gen != generation || recorder == null || partial == lastEmittedPartial) return@post
                lastEmittedPartial = partial
                detector.wordsHeard()
                reportVoice(HEARING_HOLD_MILLIS)
                if (!manual) {
                    handler.removeCallbacks(idleWords)
                    handler.postDelayed(idleWords, SpeechDetector.NO_SPEECH_TIMEOUT_MILLIS)
                }
                onPartial?.invoke(partial)
            }
        }
        liveFeed = feed
        val rec = PcmRecorder(
            onLevel = { level, pitch ->
                handler.post {
                    if (gen != generation || recorder == null) return@post
                    if (level >= MicInputPolicy.MIN_ACTIVE_LEVEL) reportReady(true)
                    onLevel?.invoke(level)
                    val now = SystemClock.elapsedRealtime()
                    val millis = (now - last).coerceAtLeast(1)
                    last = now
                    val event = detector.feed(level, millis, pitch)
                    if (detector.hasSpeechForSend) hasSpeechForSend = true
                    // Fans can have a pitch too. The ring needs a clearer rise than a tap.
                    val clear = pitch != null && pitch >= 0.8f
                    val pulse = clear && now - lastClearPitch <= 500 && level >= detector.quietLevel * 1.5f
                    if (detector.hearsVoice && (pitch == null || pulse)) reportVoice(HEARING_HOLD_MILLIS)
                    if (clear) lastClearPitch = now
                    if (manual || turnReleased) return@post
                    when (event) {
                        SpeechDetector.Event.SpeechEnded -> endHermes(gen, hermes)
                        SpeechDetector.Event.NoSpeech -> finish(gen, Result.Silence)
                        else -> Unit
                    }
                }
            },
            onChunk = { chunk -> feed.push(chunk) },
            onDeadInput = { handler.post { deadInput() } },
            preferCommunication = callAudio,
        )
        recorder = rec
        if (!rec.start(onLimit = { handler.post { endHermes(gen, hermes) } })) {
            finish(gen, Result.Failed(tr("The microphone is not available right now.")))
        } else if (manual) {
            reportReady(true)
        } else {
            // Source fallback handles zero reads. A blocked read delivers no
            // slices at all, so the detector's own clock cannot advance.
            fun checkInput() {
                if (gen != generation || recorder == null) return
                val remaining = SpeechDetector.NO_SPEECH_TIMEOUT_MILLIS - (SystemClock.elapsedRealtime() - last)
                if (remaining <= 0) deadInput() else handler.postDelayed(::checkInput, remaining)
            }
            checkInput()
        }
    }

    private fun endHermes(gen: Long, hermes: VoiceBackend) {
        if (gen != generation) return
        val audio = recorder?.stop() ?: return
        recorder = null
        stopHearing()
        val feed = liveFeed
        liveFeed = null
        onTranscribing?.invoke()
        job = scope.launch {
            try {
                // Words heard live come first; an error, an empty result or no answer
                // sends the whole recording to the upload, as iOS does.
                val live = withContext(Dispatchers.Default) { feed?.finish() }
                val text = live ?: withContext(Dispatchers.Default) { hermes.transcribe(audio) }.ifBlank { lastEmittedPartial }
                finish(gen, if (text.isEmpty()) Result.Silence else Result.Words(text))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (lastEmittedPartial.isNotBlank()) finish(gen, Result.Words(lastEmittedPartial))
                else finish(gen, Result.Failed(dashboardErrorMessage(e)))
            }
        }
    }

    private companion object {
        const val HEARING_HOLD_MILLIS = 400L
        /** Recognizers report words in bursts rather than a steady level. */
        const val RECOGNIZER_HEARING_HOLD_MILLIS = 1_000L
        const val CHIME_TAIL_MILLIS = 600L
        const val BUSY_RETRY_MILLIS = 200L
        const val READY_TIMEOUT_MILLIS = 5_000L
        const val MANUAL_RELEASE_TAIL_MILLIS = 300L
        const val MANUAL_SETTLE_MILLIS = 3_000L
        const val POST_SEGMENT_SETTLE_MILLIS = 400L
        const val END_OF_SPEECH_SETTLE_MILLIS = 650L
        const val POST_PARTIAL_SETTLE_MILLIS = 350L
        const val MAX_SETTLE_MILLIS = 1_500L
        const val PARTIAL_IDLE_STOP_MILLIS = 1_800L
        const val RECOGNIZER_PAUSE_MARGIN_MILLIS = 1_000L
        const val HERMES_TURN_TRAILING_SILENCE_MILLIS = 1_250L
    }
}
