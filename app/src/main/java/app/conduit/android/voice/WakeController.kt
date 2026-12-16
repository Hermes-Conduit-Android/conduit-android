package app.conduit.android.voice

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Foreground wake phrase listening (iOS `AppleSpeechWakeWordService` and
 * `AppState+WakePhrase`, issue #174): while Conduit is on screen and this
 * profile has a phrase, the phone's recognizer listens and
 * [WakePhraseMatcher] looks for the phrase in what it hears. A match stops
 * the listener (so the voice conversation can take the microphone) and is
 * announced on [detections]; [refresh] after the phrases or the voice
 * conversation change starts it again.
 *
 * Port notes: the recognizer is Android's [SpeechRecognizer] (on the phone when
 * it has an on-device model; iOS insists on that, Android can't always), and
 * its cycle is short, so the loop restarts it as iOS' does every 30 s. Some
 * Android recognizers play a start tone. One language: the phone's; iOS'
 * per-script recognizers (`WakeSpeechLocale`) and the CarPlay and
 * other-audio switches have no counterpart here yet.
 * **Not built or run:** see the PR.
 */
class WakeController(
    private val app: Application,
    private val prefs: VoicePrefs,
    private val profile: () -> String,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val _detections = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)

    /** One value per detection: whether the phrase starts a new conversation. */
    val detections: SharedFlow<Boolean> = _detections.asSharedFlow()

    private var started = 0
    private var held = 0
    private var recognizer: SpeechRecognizer? = null
    private var generation = 0L
    private var failures = 0
    /** Names of the recognizer in use and of the last one that worked, where [end] returns; null: the first. */
    private var currentMaker: String? = null
    private var workingMaker: String? = null
    private val cueSuppressor = SpeechCueSuppressor.forContext(app)
    private var restartRunnable: Runnable? = null
    private var restorePending = false
    private val restoreAudioRunnable = Runnable {
        restorePending = false
        cueSuppressor.restore()
    }

    /** Set while a voice conversation (or a dictation) holds the microphone. */
    var microphoneHeld: Boolean
        get() = held > 0
        set(value) { held = if (value) 1 else 0; refresh() }

    init {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { started++; refresh() }
            override fun onActivityStopped(activity: Activity) { started = (started - 1).coerceAtLeast(0); refresh() }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private fun phrases(): List<String> = prefs.wakePhrases(profile()).filter(WakePhraseMatcher::isUsable)

    private fun shouldListen(): Boolean =
        started > 0 && held == 0 && phrases().isNotEmpty() &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            (runCatching { SpeechRecognizer.isRecognitionAvailable(app) }.getOrDefault(false) ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(app) }.getOrDefault(false)))

    /** Starts or stops listening to match what should be happening now. */
    fun refresh() {
        handler.post {
            if (!shouldListen()) {
                end()
            } else if (recognizer == null && restartRunnable == null) {
                begin()
            }
        }
    }

    private fun suppressNow() {
        handler.removeCallbacks(restoreAudioRunnable)
        restorePending = false
        cueSuppressor.suppress()
    }

    private fun scheduleAudioRestore(delayMillis: Long) {
        handler.removeCallbacks(restoreAudioRunnable)
        if (!cueSuppressor.isSuppressed) {
            restorePending = false
            return
        }
        restorePending = true
        handler.postDelayed(restoreAudioRunnable, delayMillis)
    }

    private fun teardownRecognizer(suppressStopChime: Boolean) {
        val current = recognizer ?: return
        if (suppressStopChime) suppressNow()
        recognizer = null
        current.setRecognitionListener(null)
        runCatching { current.cancel() }
        runCatching { current.destroy() }
    }

    private fun cancelPendingRestart() {
        restartRunnable?.let(handler::removeCallbacks)
        restartRunnable = null
    }

    private fun end() {
        generation++
        cancelPendingRestart()
        currentMaker = workingMaker
        failures = 0
        val hadRecognizer = recognizer != null
        teardownRecognizer(suppressStopChime = hadRecognizer)
        if (hadRecognizer || restorePending) {
            scheduleAudioRestore(CHIME_TAIL_MILLIS)
        } else {
            cueSuppressor.restore()
        }
    }

    private fun begin() {
        cancelPendingRestart()
        // Suppress start/stop earcons BEFORE tearing down any prior recognizer or starting the next.
        suppressNow()
        val gen = ++generation
        // The same chain dictation uses, best first: one that keeps failing gives way to the next.
        val makers = SpeechRecognizers.makers(app)
        val index = makers.indexOfFirst { it.name == currentMaker }.coerceAtLeast(0)
        val maker = makers.getOrNull(index)
        val makerName = maker?.name
        val nextMaker = makers.getOrNull(index + 1)?.name
        // Kept across healthy short restarts: tearing down and rebinding at once disconnects on Android 16+.
        val reused = recognizer?.takeIf { makerName != null && makerName == currentMaker }
        currentMaker = makerName
        val r = reused ?: run {
            teardownRecognizer(suppressStopChime = false)
            runCatching { maker?.make() }.getOrNull()
                ?: return fail("not created", nextMaker, switchNow = true)
        }
        recognizer = r
        val attemptStartedAt = SystemClock.elapsedRealtime()
        var readyForSpeechAt: Long? = null
        r.setRecognitionListener(object : RecognitionListener {
            private var heardPartial = false

            override fun onReadyForSpeech(params: Bundle?) {
                if (gen != generation) return
                val now = SystemClock.elapsedRealtime()
                readyForSpeechAt = now
                if (reused == null) Log.i(VOICE_LOG_TAG, "wake ready maker=$makerName bindMs=${(now - attemptStartedAt).coerceAtLeast(0L)}")
                // Release mute after the start earcon finishes so normal media/TTS keeps working
                // while wake listens quietly in the foreground.
                scheduleAudioRestore(CHIME_TAIL_MILLIS)
                // A cycle that never ends restarts fresh, or switches maker unless it heard words or already worked.
                handler.postDelayed(
                    { if (gen == generation) if (heardPartial || workingMaker == makerName) restart(1_000) else fail("stall", nextMaker, switchNow = true) },
                    CYCLE_TIMEOUT_MILLIS,
                )
            }
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() {
                if (gen != generation) return
                // Mute the end-of-speech chime, then restore after the tail so segmented sessions
                // do not leave media muted between utterances.
                suppressNow()
                scheduleAudioRestore(CHIME_TAIL_MILLIS)
            }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onPartialResults(partialResults: Bundle?) {
                if (gen != generation) return
                val candidates = candidates(partialResults)
                if (candidates.isNotEmpty()) { heardPartial = true; worked() }
                heard(candidates)
            }
            override fun onResults(results: Bundle?) {
                if (gen != generation) return
                worked()
                if (!heard(candidates(results))) restart(300)
            }
            override fun onSegmentResults(segmentResults: Bundle) = onPartialResults(segmentResults)
            override fun onEndOfSegmentedSession() {
                if (gen != generation) return
                val sinceReadyMs = readyForSpeechAt?.let { SystemClock.elapsedRealtime() - it }
                if (!heardPartial && (sinceReadyMs == null || sinceReadyMs < RecognizerFallback.IMMEDIATE_FAILURE_WINDOW_MS)) {
                    fail("segment-end", nextMaker)
                } else {
                    worked()
                    restart(300)
                }
            }
            override fun onError(error: Int) {
                if (gen != generation) return
                if (wakeErrorIsFailure(error, readyForSpeechAt?.let { SystemClock.elapsedRealtime() - it })) {
                    fail("error=$error", nextMaker)
                } else {
                    worked()
                    restart(300)
                }
            }
        })
        handler.postDelayed({ if (gen == generation && readyForSpeechAt == null) fail("ready-timeout", nextMaker, switchNow = true) }, READY_TIMEOUT_MILLIS)
        runCatching {
            r.startListening(
                SpeechRecognizers.buildIntent(app, SpeechRecognizerProfile.Wake, phrases()).apply {
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                    // Continuous segmented session (API 33+) avoids 5 s timeout beeps and mic blinks.
                    if (Build.VERSION.SDK_INT >= 33) {
                        putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS)
                    }
                },
            )
        }.onFailure { if (gen == generation) fail("not started", nextMaker, switchNow = true) }
    }

    private fun worked() {
        failures = 0
        workingMaker = currentMaker
    }

    /** A few tries, then the next recognizer gets its own; after the last, wake stops until the next refresh. */
    private fun fail(reason: String, nextMaker: String?, switchNow: Boolean = false) {
        failures++
        Log.w(VOICE_LOG_TAG, "wake failed $reason maker=$currentMaker failures=$failures")
        if ((switchNow && nextMaker != null) || failures >= MAXIMUM_FAILURES) {
            if (nextMaker == null) {
                workingMaker = null
                return end()
            }
            failures = 0
            currentMaker = nextMaker
            Log.i(VOICE_LOG_TAG, "wake switch maker=$nextMaker")
        }
        restart(1_500)
    }

    private fun restart(delayMillis: Long) {
        val nextGen = ++generation
        cancelPendingRestart()
        suppressNow()
        // Short restarts keep the bound recognizer (rebinding at once disconnects on Android 16+);
        // longer backoffs tear it down and restore audio after the chime tail.
        if (delayMillis > CHIME_TAIL_MILLIS) {
            teardownRecognizer(suppressStopChime = false)
            scheduleAudioRestore(CHIME_TAIL_MILLIS)
        }
        val next = Runnable {
            restartRunnable = null
            if (nextGen == generation) if (shouldListen()) begin() else end()
        }
        restartRunnable = next
        handler.postDelayed(next, delayMillis)
    }

    private fun candidates(bundle: Bundle?): List<String> = wakeCandidates(
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty(),
        bundle?.getStringArrayList("android.speech.extra.UNSTABLE_TEXT").orEmpty(),
    )

    private fun heard(candidates: List<String>): Boolean {
        val phrases = phrases()
        for (text in candidates) {
            if (WakePhraseMatcher.match(text, phrases) != null) {
                // Stopped before the announcement, so the microphone is free to be taken.
                end()
                _detections.tryEmit(prefs.wakeStartsFresh)
                return true
            }
        }
        return false
    }

    private companion object {
        const val MAXIMUM_FAILURES = 3
        const val READY_TIMEOUT_MILLIS = 5_000L
        const val CYCLE_TIMEOUT_MILLIS = 30_000L
        /** Keeps suppression through Android's remote recognition service start/stop earcon tail. */
        const val CHIME_TAIL_MILLIS = 600L
    }
}

/** Non-blank stable results with the recognizer's unstable tail, plus their combination when both have text. */
internal fun wakeCandidates(results: List<String>, unstable: List<String>): List<String> {
    val stable = results.filter { it.isNotBlank() }
    val draft = unstable.filter { it.isNotBlank() }
    val combined = if (stable.isNotEmpty() && draft.isNotEmpty()) listOf("${stable.first()} ${draft.first()}") else emptyList()
    return stable + combined + draft
}

/** Silence is normal while wake listens, unless it comes before or right after ready: then the recognizer is broken. */
// One that never calls onReadyForSpeech is treated as broken too, as dictation does.
internal fun wakeErrorIsFailure(error: Int, sinceReadyMs: Long?): Boolean = when (error) {
    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
        sinceReadyMs == null || sinceReadyMs < RecognizerFallback.IMMEDIATE_FAILURE_WINDOW_MS
    else -> true
}
