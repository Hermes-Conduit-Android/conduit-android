package app.conduit.android.voice

/** Minimal seam over a running Android SpeechRecognizer instance for pure-JVM testing. */
interface DictationRecognizer {
    fun startListening()
    fun stopListening()
    fun destroy()
}

/** Callbacks delivered by a [DictationRecognizer] to [AndroidDictationDriver]. */
interface DictationRecognizerCallbacks {
    fun onReadyForSpeech()
    fun onBeginningOfSpeech()
    fun onEndOfSpeech()
    fun onPartialResult(text: String)
    fun onSegmentResult(text: String)
    fun onEndOfSegmentedSession()
    fun onFinalResult(text: String)
    fun onError(error: Int)
}

/** Factory for one candidate speech recognizer (e.g. on-device, system default, installed service). */
class DictationRecognizerMaker(
    val name: String,
    val create: (DictationRecognizerCallbacks) -> DictationRecognizer,
)

/** Minimal main-thread scheduler seam so stop-earcon tails and retries test deterministically on the JVM. */
interface DictationScheduler {
    /** Schedules [action] after [delayMillis] and returns a handle that cancels it. */
    fun postDelayed(delayMillis: Long, action: () -> Unit): () -> Unit
}

/**
 * Pure-Kotlin driver for Android [android.speech.SpeechRecognizer] composer dictation.
 *
 * Lifecycle guarantees:
 * - Keeps listening after the recognizer ends on its own once it has heard words
 *   (modeled on Kyllene's `AndroidDeviceDictation`): commits partial words and restarts
 *   the same recognizer until Stop is tapped or a resumed session ends with silence
 *   (`ERROR_NO_MATCH` / `ERROR_SPEECH_TIMEOUT`); repeated failures end with a message.
 * - Engages [SpeechCueSuppressor] before creating/starting the recognizer and keeps it
 *   active through `onEndOfSpeech()` + [CHIME_TAIL_MILLIS] stop-earcon tail.
 * - Guarantees synchronous [SpeechCueSuppressor.restore] on `cancel()`, `destroy()`,
 *   startup failure, settle expiry, and whenever the stop-earcon tail has elapsed.
 */
internal class AndroidDictationDriver(
    private val cueSuppressor: SpeechCueSuppressor,
    private val scheduler: DictationScheduler,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val onLogWarning: (String) -> Unit = {},
    private val onTranscriptChanged: (String) -> Unit,
    private val onStateChanged: (isDictating: Boolean, isCapturing: Boolean, settleCanEnd: Boolean) -> Unit,
    private val formatSegment: (String) -> String = { it },
    private val onFinished: (producedText: Boolean) -> Unit,
    private val onFailure: (String) -> Unit,
    private val onFallbackToHermes: (permissionFailed: Boolean) -> Boolean,
    private val micUnavailableMessage: () -> String,
    private val unavailableMessage: () -> String,
    private val permissionRequiredMessage: () -> String,
) {
    var isDictating: Boolean = false
        private set

    var isCapturing: Boolean = false
        private set

    var settleCanEnd: Boolean = false
        private set

    /** True once the bound recognizer has reported ready-for-speech (or already delivered speech). */
    var isReadyForSpeech: Boolean = false
        private set

    private var makers: List<DictationRecognizerMaker> = emptyList()
    private var makerIndex = 0
    private var recognizer: DictationRecognizer? = null
    private var transcript = DictationTranscript()
    private var generation = 0L
    private var producedText = false
    private var beganSpeech = false
    private var permissionFailed = false
    private var stopped = false
    private var graceRetries = 0
    private var transientRetries = 0
    private var sessionHeardWords = false
    private var resumed = false
    private var resumeRetries = 0
    private var startedAtMillis = 0L
    private var readyForSpeechAtMillis = 0L

    private val sessionTimers = mutableListOf<() -> Unit>()
    private val readyTimer = OneShotTimer()
    private val settleTimer = OneShotTimer()
    private val restoreAudioTimer = OneShotTimer()

    private inner class OneShotTimer {
        private var cancelHandle: (() -> Unit)? = null
        val isPending: Boolean get() = cancelHandle != null
        fun cancel() { cancelHandle?.invoke(); cancelHandle = null }
        fun schedule(delayMillis: Long, action: () -> Unit) {
            cancel()
            cancelHandle = scheduler.postDelayed(delayMillis) { cancelHandle = null; action() }
        }
    }

    /**
     * Starts listening with the first available recognizer in [candidateMakers].
     * Returns `false` if [candidateMakers] is empty so the caller can try Hermes fallback.
     * Rethrows any exception thrown while creating or starting the recognizer after
     * restoring audio synchronously.
     */
    fun start(candidateMakers: List<DictationRecognizerMaker>): Boolean {
        if (candidateMakers.isEmpty()) {
            restoreAudioNow()
            return false
        }
        cancelSessionTimers()
        restoreAudioTimer.cancel()
        makers = candidateMakers
        makerIndex = 0
        val gen = ++generation
        transcript = DictationTranscript()
        producedText = false
        beganSpeech = false
        permissionFailed = false
        stopped = false
        graceRetries = 0
        transientRetries = 0
        sessionHeardWords = false
        resumed = false
        resumeRetries = 0
        startedAtMillis = clockMillis()
        readyForSpeechAtMillis = 0L
        isReadyForSpeech = false

        // Suppress start/stop earcons BEFORE creating and binding the SpeechRecognizer.
        cueSuppressor.suppress()
        try {
            val made = makers[0].create(Listener(gen))
            recognizer = made
            isCapturing = true
            isDictating = true
            settleCanEnd = false
            onStateChanged(true, true, false)
            made.startListening()
            scheduleReadyWatchdog(gen)
            scheduleSessionTimer(MAXIMUM_MILLIS) {
                if (generation == gen && isDictating && !stopped) stop()
            }
            return true
        } catch (e: Exception) {
            clearSession()
            onStateChanged(false, false, false)
            restoreAudioNow()
            throw e
        }
    }

    /** User tapped Stop: stop capturing, wait briefly for final words to settle, then finish. */
    fun stop() {
        if (!isDictating || stopped) return
        stopped = true
        isCapturing = false
        settleCanEnd = false
        readyTimer.cancel()
        onStateChanged(true, false, false)
        val gen = generation
        runCatching { recognizer?.stopListening() }
        scheduleSettleFinish(gen, SETTLE_MILLIS)
    }

    /** Ends immediately while keeping cue suppression through the remote cancel/stop chime tail. */
    fun cancel() {
        if (isDictating) {
            finish(restoreDelayMillis = CHIME_TAIL_MILLIS, formatTrailing = false)
        } else {
            cancelSessionTimers()
            teardownRecognizer()
            if (!restoreAudioTimer.isPending && cueSuppressor.isSuppressed) {
                scheduleAudioRestore(CHIME_TAIL_MILLIS)
            }
        }
    }

    /** Tears down all resources and synchronously restores any suppressed audio streams. */
    fun destroy() {
        if (isDictating) {
            finish(restoreDelayMillis = 0L, formatTrailing = false)
        } else {
            cancelSessionTimers()
            teardownRecognizer()
            restoreAudioNow()
        }
    }

    /** Immediately restores any suppressed audio streams, cancelling any pending tail timer. */
    fun restoreAudioNow() {
        restoreAudioTimer.cancel()
        cueSuppressor.restore()
    }

    private fun clearSession() {
        generation++
        cancelSessionTimers()
        teardownRecognizer()
        isCapturing = false
        settleCanEnd = false
        isDictating = false
        isReadyForSpeech = false
    }

    private fun finish(restoreDelayMillis: Long, formatTrailing: Boolean = true) {
        if (!isDictating) return
        val formattedText = if (formatTrailing && producedText && transcript.formatCurrent(formatSegment)) {
            transcript.text
        } else {
            null
        }
        val produced = producedText
        clearSession()
        formattedText?.let(onTranscriptChanged)
        onStateChanged(false, false, false)
        scheduleAudioRestore(restoreDelayMillis)
        onFinished(produced)
    }

    private fun fail(gen: Long, message: String) {
        if (gen != generation || !isDictating) return
        onFailure(message)
        finish(restoreDelayMillis = CHIME_TAIL_MILLIS)
    }

    private fun teardownRecognizer() {
        recognizer?.let { runCatching { it.destroy() } }
        recognizer = null
    }

    private fun scheduleSessionTimer(delayMillis: Long, action: () -> Unit) {
        var cancel: (() -> Unit)? = null
        cancel = scheduler.postDelayed(delayMillis) {
            cancel?.let(sessionTimers::remove)
            action()
        }
        sessionTimers.add(cancel)
    }

    private fun cancelSessionTimers() {
        readyTimer.cancel()
        settleTimer.cancel()
        val pending = sessionTimers.toList()
        sessionTimers.clear()
        pending.forEach { it() }
    }

    private fun scheduleReadyWatchdog(gen: Long) = readyTimer.schedule(READY_TIMEOUT_MILLIS) {
        if (generation != gen || !isDictating || stopped || isReadyForSpeech || producedText) return@schedule
        onLogWarning("${makers.getOrNull(makerIndex)?.name} timed out before onReadyForSpeech")
        if (!tryNextRecognizer(gen, 0)) noRecognizerLeft(gen)
    }

    private fun scheduleSettleFinish(gen: Long, delayMillis: Long) = settleTimer.schedule(delayMillis) {
        if (generation == gen && isDictating) finish(restoreDelayMillis = CHIME_TAIL_MILLIS)
    }

    private fun markReady() {
        readyTimer.cancel()
        if (isReadyForSpeech) return
        isReadyForSpeech = true
        readyForSpeechAtMillis = clockMillis()
        onStateChanged(isDictating, isCapturing, settleCanEnd)
    }

    private fun scheduleAudioRestore(delayMillis: Long) {
        restoreAudioTimer.cancel()
        if (!cueSuppressor.isSuppressed) return
        if (delayMillis <= 0L) cueSuppressor.restore() else restoreAudioTimer.schedule(delayMillis) { cueSuppressor.restore() }
    }

    private fun withinInitialGraceWindow(): Boolean =
        (clockMillis() - startedAtMillis).coerceAtLeast(0L) < DictationErrorPolicy.INITIAL_GRACE_WINDOW_MILLIS

    private fun retrySameRecognizer(gen: Long, delayMillis: Long) {
        val active = recognizer ?: run {
            finish(restoreDelayMillis = CHIME_TAIL_MILLIS)
            return
        }
        // Keep cue suppression continuously engaged across the single retry.
        restoreAudioTimer.cancel()
        cueSuppressor.suppress()
        isReadyForSpeech = false
        readyForSpeechAtMillis = 0L
        transcript.markUtteranceBoundary()
        scheduleSessionTimer(delayMillis) {
            if (generation == gen && isDictating && !stopped) {
                scheduleReadyWatchdog(gen)
                runCatching { active.startListening() }
                    .onFailure { if (!tryNextRecognizer(gen, -1)) noRecognizerLeft(gen) }
            }
        }
    }

    /** The recognizer ended by itself after hearing words: keep the words and listen again until Stop or a silent session. */
    private fun resumeListening(gen: Long, delayMillis: Long = RESTART_DELAY_MILLIS) {
        val active = recognizer ?: return finish(restoreDelayMillis = CHIME_TAIL_MILLIS)
        resumed = true
        sessionHeardWords = false
        if (transcript.current.isNotEmpty()) {
            transcript.receiveSegment(formatSegment(transcript.current))
            onTranscriptChanged(transcript.text)
            if (gen != generation || !isDictating) return
        }
        // isReadyForSpeech stays true so the button keeps showing Stop across the short gap.
        scheduleSessionTimer(delayMillis) {
            if (generation != gen || !isDictating || stopped) return@scheduleSessionTimer
            readyTimer.schedule(READY_TIMEOUT_MILLIS) { fail(gen, unavailableMessage()) }
            runCatching { active.startListening() }.onFailure { fail(gen, unavailableMessage()) }
        }
    }

    private fun tryNextRecognizer(gen: Long, error: Int): Boolean {
        onLogWarning("${makers.getOrNull(makerIndex)?.name} failed with error $error")
        while (SpeechRecognizers.canTryNext(makerIndex, makers.size, producedText)) {
            makerIndex++
            teardownRecognizer()
            readyTimer.cancel()
            isReadyForSpeech = false
            readyForSpeechAtMillis = 0L
            onStateChanged(isDictating, isCapturing, settleCanEnd)
            restoreAudioTimer.cancel()
            cueSuppressor.suppress()
            val next = runCatching { makers[makerIndex].create(Listener(gen)) }.getOrNull() ?: continue
            recognizer = next
            scheduleSessionTimer(0L) {
                if (generation == gen && isDictating && !stopped) {
                    scheduleReadyWatchdog(gen)
                    runCatching { next.startListening() }
                        .onFailure { if (!tryNextRecognizer(gen, -1)) noRecognizerLeft(gen) }
                }
            }
            return true
        }
        return false
    }

    private fun noRecognizerLeft(gen: Long) {
        if (gen != generation || !isDictating) return
        if (producedText) {
            finish(restoreDelayMillis = CHIME_TAIL_MILLIS)
            return
        }
        onLogWarning("no recognizer worked: Hermes takes the dictation")
        clearSession()
        scheduleAudioRestore(CHIME_TAIL_MILLIS)
        if (onFallbackToHermes(permissionFailed)) return
        onStateChanged(false, false, false)
        onFailure(if (permissionFailed) permissionRequiredMessage() else unavailableMessage())
        onFinished(false)
    }

    private fun acceptText(text: String, apply: (String) -> Unit) {
        if (text.isEmpty()) return
        markReady()
        beganSpeech = true
        transientRetries = 0
        sessionHeardWords = true
        resumeRetries = 0
        apply(text)
        producedText = true
        onTranscriptChanged(transcript.text)
    }

    private inner class Listener(private val gen: Long) : DictationRecognizerCallbacks {
        override fun onReadyForSpeech() {
            if (gen != generation || !isDictating) return
            transientRetries = 0
            markReady()
        }

        override fun onBeginningOfSpeech() {
            if (gen != generation || !isDictating) return
            markReady()
            beganSpeech = true
        }

        override fun onEndOfSpeech() = Unit

        override fun onPartialResult(text: String) {
            if (gen == generation && isDictating) acceptText(text) { transcript.receive(it, endsUtterance = false) }
        }

        override fun onSegmentResult(text: String) {
            if (gen != generation || !isDictating || text.isEmpty()) return
            acceptText(text) { transcript.receiveSegment(formatSegment(it)) }
            if (gen == generation && isDictating && stopped) scheduleSettleFinish(gen, POST_SEGMENT_SETTLE_MILLIS)
        }

        override fun onEndOfSegmentedSession() {
            if (gen != generation || !isDictating) return
            if (!stopped && sessionHeardWords) return resumeListening(gen)
            val sinceReadyMs = readyForSpeechAtMillis.takeIf { it > 0L }?.let { (clockMillis() - it).coerceAtLeast(0L) }
            val action = RecognizerFallback.action(
                RecognizerFallback.Kind.NoMatchOrTimeout,
                sinceReadyMs,
                heardWords = producedText || beganSpeech,
                turnReleased = stopped,
            )
            if (action == RecognizerFallback.Action.TryNextMaker) {
                if (!tryNextRecognizer(gen, 0)) noRecognizerLeft(gen)
            } else {
                finish(restoreDelayMillis = CHIME_TAIL_MILLIS)
            }
        }

        override fun onFinalResult(text: String) {
            if (gen != generation || !isDictating) return
            acceptText(text) { transcript.receive(formatSegment(it), endsUtterance = true) }
            if (gen != generation || !isDictating) return
            if (!stopped && sessionHeardWords) return resumeListening(gen)
            when (
                DictationErrorPolicy.decideOnFinalResult(
                    stopped = stopped,
                    hasResultText = text.isNotEmpty(),
                    producedText = producedText,
                    beganSpeech = beganSpeech,
                    withinInitialGraceWindow = withinInitialGraceWindow(),
                    graceRetries = graceRetries,
                )
            ) {
                DictationErrorPolicy.Action.FinishCleanly ->
                    finish(restoreDelayMillis = CHIME_TAIL_MILLIS)
                DictationErrorPolicy.Action.GraceRetry -> {
                    graceRetries++
                    retrySameRecognizer(gen, RESTART_DELAY_MILLIS)
                }
                else -> finish(restoreDelayMillis = CHIME_TAIL_MILLIS)
            }
        }

        override fun onError(error: Int) {
            if (gen != generation || !isDictating) return
            onLogWarning("recognizer error $error")
            if (!stopped && sessionHeardWords) return resumeListening(gen, BUSY_RETRY_DELAY_MILLIS)
            if (!stopped && resumed && error != ERROR_NO_MATCH && error != ERROR_SPEECH_TIMEOUT) {
                if (resumeRetries++ < DictationErrorPolicy.MAX_TRANSIENT_RETRIES) return resumeListening(gen, BUSY_RETRY_DELAY_MILLIS)
                return fail(gen, unavailableMessage())
            }
            when (
                DictationErrorPolicy.decide(
                    error = error,
                    stopped = stopped,
                    producedText = producedText,
                    transientRetries = transientRetries,
                    beganSpeech = beganSpeech,
                    withinInitialGraceWindow = withinInitialGraceWindow(),
                    graceRetries = graceRetries,
                )
            ) {
                DictationErrorPolicy.Action.FinishCleanly ->
                    finish(restoreDelayMillis = CHIME_TAIL_MILLIS)
                DictationErrorPolicy.Action.GraceRetry -> {
                    graceRetries++
                    retrySameRecognizer(gen, RESTART_DELAY_MILLIS)
                }
                DictationErrorPolicy.Action.RetryAfterBackoff -> {
                    transientRetries++
                    retrySameRecognizer(gen, BUSY_RETRY_DELAY_MILLIS)
                }
                DictationErrorPolicy.Action.FailMicrophone ->
                    fail(gen, micUnavailableMessage())
                DictationErrorPolicy.Action.FallbackOrFail -> {
                    if (error == ERROR_INSUFFICIENT_PERMISSIONS) permissionFailed = true
                    if (!tryNextRecognizer(gen, error)) noRecognizerLeft(gen)
                }
            }
        }
    }

    companion object {
        /** As iOS' `VoiceMessageRecorder.maximumDuration`: 15 minutes. */
        const val MAXIMUM_MILLIS = 15 * 60 * 1000L
        /** Generous settle after manual stop so formatted final segments can land. */
        const val SETTLE_MILLIS = 3_000L
        /** Brief trailing settle once a post-stop segment has already arrived. */
        const val POST_SEGMENT_SETTLE_MILLIS = 400L
        /** Switch to the next recognizer if one never reaches onReadyForSpeech. */
        const val READY_TIMEOUT_MILLIS = 6_000L
        /** Keeps suppression through Android's remote recognition service stop/cancel earcon tail. */
        const val CHIME_TAIL_MILLIS = 600L
        /** Brief pause before the single opening grace retry. */
        const val RESTART_DELAY_MILLIS = 120L
        /** Backoff after transient ERROR_RECOGNIZER_BUSY before any words arrive. */
        const val BUSY_RETRY_DELAY_MILLIS = 250L
        private const val ERROR_INSUFFICIENT_PERMISSIONS = 9
        private const val ERROR_SPEECH_TIMEOUT = 6
        private const val ERROR_NO_MATCH = 7
    }
}
