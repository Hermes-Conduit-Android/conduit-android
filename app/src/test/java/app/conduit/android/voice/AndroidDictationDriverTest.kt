package app.conduit.android.voice

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidDictationDriverTest {
    private class FakeAudioController(
        private val volumes: MutableMap<Int, Int> = mutableMapOf(
            AudioManager.STREAM_MUSIC to 8,
            AudioManager.STREAM_NOTIFICATION to 5,
            AudioManager.STREAM_SYSTEM to 4,
            AudioManager.STREAM_DTMF to 3,
        ),
    ) : AudioStreamController {
        val muted = mutableSetOf<Int>()
        val muteCalls = mutableListOf<Int>()
        val unmuteCalls = mutableListOf<Int>()

        override fun isStreamMuted(stream: Int): Boolean = stream in muted
        override fun streamVolume(stream: Int): Int = volumes[stream] ?: 0
        override fun muteStream(stream: Int) {
            muteCalls += stream
            muted += stream
        }
        override fun unmuteStream(stream: Int) {
            unmuteCalls += stream
            muted -= stream
        }
    }

    private class FakeScheduler {
        var nowMillis: Long = 1_000L
        private data class Entry(val runAt: Long, val action: () -> Unit, var cancelled: Boolean = false)
        private val entries = mutableListOf<Entry>()

        val scheduler = object : DictationScheduler {
            override fun postDelayed(delayMillis: Long, action: () -> Unit): () -> Unit {
                val entry = Entry(nowMillis + delayMillis.coerceAtLeast(0L), action)
                entries += entry
                return { entry.cancelled = true }
            }
        }

        fun advanceBy(millis: Long) {
            val target = nowMillis + millis
            while (true) {
                val next = entries
                    .filter { !it.cancelled && it.runAt <= target }
                    .minByOrNull { it.runAt }
                    ?: break
                entries.remove(next)
                nowMillis = next.runAt
                next.action()
            }
            nowMillis = target
        }
    }

    private class FakeRecognizer(
        val callbacks: DictationRecognizerCallbacks,
        private val onStartHook: () -> Unit = {},
    ) : DictationRecognizer {
        var startCount = 0
        var stopCount = 0
        var destroyCount = 0

        override fun startListening() {
            startCount++
            onStartHook()
        }
        override fun stopListening() { stopCount++ }
        override fun destroy() { destroyCount++ }
    }

    private class Harness(
        formatSegment: (String) -> String = { it },
    ) {
        val audio = FakeAudioController()
        val suppressor = SpeechCueSuppressor(audio)
        val clock = FakeScheduler()
        val transcripts = mutableListOf<String>()
        val finished = mutableListOf<Boolean>()
        val failures = mutableListOf<String>()
        var hermesFallbackCount = 0
        var hermesFallbackSucceeds = false
        var activeRecognizer: FakeRecognizer? = null
        var suppressedAtCreate = false
        var suppressedAtStart = false

        val driver = AndroidDictationDriver(
            cueSuppressor = suppressor,
            scheduler = clock.scheduler,
            clockMillis = { clock.nowMillis },
            onTranscriptChanged = { transcripts += it },
            onStateChanged = { _, _, _ -> },
            formatSegment = formatSegment,
            onFinished = { finished += it },
            onFailure = { failures += it },
            onFallbackToHermes = {
                hermesFallbackCount++
                hermesFallbackSucceeds
            },
            micUnavailableMessage = { "mic-unavailable" },
            unavailableMessage = { "dictation-unavailable" },
            permissionRequiredMessage = { "permission-required" },
        )

        fun maker(
            name: String = "fake",
            throwOnStart: Boolean = false,
        ): DictationRecognizerMaker = DictationRecognizerMaker(name) { cb ->
            suppressedAtCreate = suppressor.isSuppressed
            val rec = FakeRecognizer(cb) {
                suppressedAtStart = suppressor.isSuppressed
                if (throwOnStart) throw IllegalStateException("start failed")
            }
            activeRecognizer = rec
            rec
        }
    }

    @Test fun resumesAfterFinalResultsThenStopsOnSilentSessionAndRestoresCuesAfterStopEarconTail() {
        val h = Harness()
        assertTrue(h.driver.start(listOf(h.maker())))

        // Cue suppression must be engaged BEFORE creating and starting the recognizer.
        assertTrue(h.suppressedAtCreate)
        assertTrue(h.suppressedAtStart)
        assertTrue(h.suppressor.isSuppressed)
        assertTrue(h.driver.isDictating)
        assertTrue(h.driver.isCapturing)

        val rec = h.activeRecognizer!!
        assertEquals(1, rec.startCount)

        // Start/speech callbacks must not unmute early.
        rec.callbacks.onReadyForSpeech()
        rec.callbacks.onBeginningOfSpeech()
        rec.callbacks.onPartialResult("What")
        rec.callbacks.onPartialResult("What time")
        rec.callbacks.onPartialResult("What time is")
        rec.callbacks.onPartialResult("What time is it")
        assertTrue(h.suppressor.isSuppressed)

        // End of speech starts the stop-earcon tail; final result arriving 50ms later auto-stops cleanly.
        h.clock.advanceBy(1_800L)
        rec.callbacks.onEndOfSpeech()
        assertTrue(h.suppressor.isSuppressed)

        h.clock.advanceBy(50L)
        rec.callbacks.onFinalResult("What time is it?")
        assertTrue(h.driver.isDictating)

        // The session heard words, so it restarts the same recognizer after the short gap.
        h.clock.advanceBy(AndroidDictationDriver.RESTART_DELAY_MILLIS)
        assertTrue(h.driver.isDictating)
        assertEquals(2, rec.startCount)

        // A resumed session that ends without hearing words finishes dictation.
        rec.callbacks.onError(7 /* ERROR_NO_MATCH */)

        // Dictation auto-stopped cleanly after the silent resumed session.
        assertFalse(h.driver.isDictating)
        assertFalse(h.driver.isCapturing)
        assertEquals(2, rec.startCount)
        assertEquals(1, rec.destroyCount)
        assertEquals("What time is it?", h.transcripts.last())
        assertEquals(listOf(true), h.finished)
        assertTrue(h.failures.isEmpty())

        // Still suppressed for the remaining 300ms stop-earcon tail, then guaranteed restored.
        assertTrue(h.suppressor.isSuppressed)
        h.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)
        assertTrue(h.audio.muted.isEmpty())
    }

    @Test fun staysSuppressedThroughSlowFinalResultAndResumedSessionTeardownTail() {
        val h = Harness()
        assertTrue(h.driver.start(listOf(h.maker())))
        val rec = h.activeRecognizer!!

        rec.callbacks.onBeginningOfSpeech()
        rec.callbacks.onPartialResult("Hello world")
        rec.callbacks.onEndOfSpeech()

        // Even if cloud STT takes 800ms after onEndOfSpeech, suppression stays engaged
        // until the recognizer is actually torn down so cancel()/destroy() can't leak a stop chime.
        h.clock.advanceBy(800L)
        assertTrue(h.suppressor.isSuppressed)

        rec.callbacks.onFinalResult("Hello world")
        assertTrue(h.driver.isDictating)
        h.clock.advanceBy(AndroidDictationDriver.RESTART_DELAY_MILLIS)
        assertEquals(2, rec.startCount)
        assertTrue(h.driver.isDictating)
        rec.callbacks.onError(7 /* ERROR_NO_MATCH */)
        assertFalse(h.driver.isDictating)
        assertEquals(1, rec.destroyCount)
        assertTrue(h.suppressor.isSuppressed)

        // Restores cleanly once the post-teardown chime tail elapses.
        h.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)
        assertTrue(h.audio.muted.isEmpty())
        assertEquals(2, rec.startCount)
    }

    @Test fun resumesAfterNoMatchAndSpeechTimeoutPreservingPartialsThenStopsOnSilentSession() {
        for (errorCode in listOf(6 /* ERROR_SPEECH_TIMEOUT */, 7 /* ERROR_NO_MATCH */)) {
            val h = Harness()
            assertTrue(h.driver.start(listOf(h.maker())))
            val rec = h.activeRecognizer!!

            rec.callbacks.onBeginningOfSpeech()
            rec.callbacks.onPartialResult("What time is it")
            h.clock.advanceBy(2_000L)
            rec.callbacks.onError(errorCode)
            assertTrue("error $errorCode after words should keep listening", h.driver.isDictating)
            h.clock.advanceBy(AndroidDictationDriver.BUSY_RETRY_DELAY_MILLIS)
            assertEquals(2, rec.startCount)
            assertTrue(h.driver.isDictating)

            // The resumed session heard no words, so it ends dictation cleanly.
            rec.callbacks.onError(errorCode)

            assertFalse("error $errorCode on silent resumed session should finish", h.driver.isDictating)
            assertEquals(2, rec.startCount)
            assertEquals(1, rec.destroyCount)
            assertEquals(listOf("What time is it", "What time is it"), h.transcripts)
            assertEquals(listOf(true), h.finished)
            assertTrue(h.failures.isEmpty())

            h.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
            assertFalse(h.suppressor.isSuppressed)
            assertTrue(h.audio.muted.isEmpty())
        }
    }

    @Test fun normalSilenceWithNoSpeechAutoStopsCleanlyWithoutRestartLoop() {
        val h = Harness()
        assertTrue(h.driver.start(listOf(h.maker())))
        val rec = h.activeRecognizer!!

        // User tapped mic and didn't say anything for 5s (past opening grace window).
        h.clock.advanceBy(5_000L)
        rec.callbacks.onError(6 /* ERROR_SPEECH_TIMEOUT */)

        assertFalse(h.driver.isDictating)
        assertEquals(1, rec.startCount)
        assertEquals(listOf(false), h.finished)
        assertTrue(h.failures.isEmpty())

        h.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)
        assertTrue(h.audio.muted.isEmpty())
    }

    @Test fun immediateZeroSpeechNoMatchRetriesAtMostOnceWithContinuousSuppressionThenAutoStops() {
        val h = Harness()
        assertTrue(h.driver.start(listOf(h.maker())))
        val rec = h.activeRecognizer!!

        // Spurious instantaneous NO_MATCH 200ms after start (zero speech).
        h.clock.advanceBy(200L)
        rec.callbacks.onError(7 /* ERROR_NO_MATCH */)
        assertTrue(h.driver.isDictating)
        assertTrue(h.suppressor.isSuppressed)

        // Single grace retry runs after RESTART_DELAY_MILLIS without unmuting in between.
        h.clock.advanceBy(AndroidDictationDriver.RESTART_DELAY_MILLIS)
        assertEquals(2, rec.startCount)
        assertEquals(SpeechCueSuppressor.DEFAULT_STREAMS.size, h.audio.muteCalls.size)
        assertTrue(h.audio.unmuteCalls.isEmpty())

        // Second NO_MATCH auto-stops cleanly — never loops.
        h.clock.advanceBy(200L)
        rec.callbacks.onError(7 /* ERROR_NO_MATCH */)
        assertFalse(h.driver.isDictating)
        assertEquals(2, rec.startCount)
        assertEquals(listOf(false), h.finished)

        h.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)
        assertTrue(h.audio.muted.isEmpty())
    }

    @Test fun manualStopRestoresAudioOnFinalResultOrSettleExpiry() {
        // Case 1: stop() followed by final result restores after remaining chime tail.
        val h1 = Harness()
        assertTrue(h1.driver.start(listOf(h1.maker())))
        val rec1 = h1.activeRecognizer!!
        rec1.callbacks.onPartialResult("Ship it")
        h1.driver.stop()
        assertEquals(1, rec1.stopCount)
        assertFalse(h1.driver.isCapturing)
        assertTrue(h1.driver.isDictating)
        assertTrue(h1.suppressor.isSuppressed)

        h1.clock.advanceBy(100L)
        rec1.callbacks.onFinalResult("Ship it")
        assertFalse(h1.driver.isDictating)
        h1.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h1.suppressor.isSuppressed)
        assertTrue(h1.audio.muted.isEmpty())

        // Case 2: stop() with no final callback keeps suppression through the post-teardown
        // chime tail after settle expires, then restores cleanly.
        val h2 = Harness()
        assertTrue(h2.driver.start(listOf(h2.maker())))
        h2.driver.stop()
        assertTrue(h2.suppressor.isSuppressed)
        h2.clock.advanceBy(AndroidDictationDriver.SETTLE_MILLIS)
        assertFalse(h2.driver.isDictating)
        assertTrue(h2.suppressor.isSuppressed)
        h2.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h2.suppressor.isSuppressed)
        assertTrue(h2.audio.muted.isEmpty())
    }

    @Test fun cancelHoldsStopChimeTailWhileDestroyRestoresSynchronously() {
        // cancel() mid-dictation tears down the recognizer and keeps suppression through the
        // remote cancel/stop chime tail before restoring.
        val h1 = Harness()
        assertTrue(h1.driver.start(listOf(h1.maker())))
        assertTrue(h1.suppressor.isSuppressed)
        h1.driver.cancel()
        assertFalse(h1.driver.isDictating)
        assertTrue(h1.suppressor.isSuppressed)
        h1.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h1.suppressor.isSuppressed)
        assertTrue(h1.audio.muted.isEmpty())

        // destroy() after onFinalResult (while stop-earcon tail is still pending) restores synchronously.
        val h2 = Harness()
        assertTrue(h2.driver.start(listOf(h2.maker())))
        val rec2 = h2.activeRecognizer!!
        rec2.callbacks.onEndOfSpeech()
        rec2.callbacks.onFinalResult("Done")
        h2.clock.advanceBy(AndroidDictationDriver.RESTART_DELAY_MILLIS)
        assertEquals(2, rec2.startCount)
        rec2.callbacks.onError(7 /* ERROR_NO_MATCH */)
        assertFalse(h2.driver.isDictating)
        assertTrue(h2.suppressor.isSuppressed) // tail pending
        h2.driver.destroy()
        assertFalse(h2.suppressor.isSuppressed) // synchronously restored
        assertTrue(h2.audio.muted.isEmpty())
    }

    @Test fun startupExceptionAndErrorAudioAlwaysRestoreAudio() {
        // Exception during startListening restores synchronously.
        val h1 = Harness()
        var threw = false
        try {
            h1.driver.start(listOf(h1.maker(throwOnStart = true)))
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertFalse(h1.driver.isDictating)
        assertFalse(h1.suppressor.isSuppressed)
        assertTrue(h1.audio.muted.isEmpty())

        // ERROR_AUDIO fails cleanly and restores audio after chime tail.
        val h2 = Harness()
        assertTrue(h2.driver.start(listOf(h2.maker())))
        h2.activeRecognizer!!.callbacks.onError(3 /* ERROR_AUDIO */)
        assertFalse(h2.driver.isDictating)
        assertEquals(listOf("mic-unavailable"), h2.failures)
        h2.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h2.suppressor.isSuppressed)
        assertTrue(h2.audio.muted.isEmpty())
    }

    @Test fun segmentedSessionKeepsListeningAcrossPausesAndResumesAfterSessionEnds() {
        val h = Harness()
        assertTrue(h.driver.start(listOf(h.maker())))
        val rec = h.activeRecognizer!!

        assertFalse(h.driver.isReadyForSpeech)
        rec.callbacks.onReadyForSpeech()
        assertTrue(h.driver.isReadyForSpeech)

        rec.callbacks.onPartialResult("First sentence")
        rec.callbacks.onSegmentResult("First sentence.")
        // Still listening in the same recognizer session without restarting.
        assertTrue(h.driver.isDictating)
        assertTrue(h.driver.isCapturing)
        assertEquals(1, rec.startCount)
        assertEquals("First sentence.", h.transcripts.last())

        // User pauses 4 s mid-dictation, then speaks a second sentence.
        h.clock.advanceBy(4_000L)
        rec.callbacks.onPartialResult("Second sentence")
        assertEquals("First sentence. Second sentence", h.transcripts.last())
        rec.callbacks.onSegmentResult("Second sentence?")
        assertEquals("First sentence. Second sentence?", h.transcripts.last())
        assertTrue(h.driver.isDictating)

        // Recognizer ends the segmented session after trailing silence; it restarts.
        rec.callbacks.onEndOfSegmentedSession()
        assertTrue(h.driver.isDictating)
        h.clock.advanceBy(AndroidDictationDriver.RESTART_DELAY_MILLIS)
        assertEquals(2, rec.startCount)
        assertTrue(h.driver.isDictating)

        // The resumed session heard no words, so it ends dictation.
        rec.callbacks.onError(7 /* ERROR_NO_MATCH */)
        assertFalse(h.driver.isDictating)
        assertEquals(2, rec.startCount)
        assertEquals(listOf(true), h.finished)
        assertTrue(h.failures.isEmpty())

        h.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)
        assertTrue(h.audio.muted.isEmpty())
    }

    @Test fun readyTimeoutAndImmediateEmptySegmentEndFailOverToNextMaker() {
        val h1 = Harness()
        assertTrue(h1.driver.start(listOf(h1.maker("stalled"), h1.maker("working"))))
        val first = h1.activeRecognizer!!
        h1.clock.advanceBy(AndroidDictationDriver.READY_TIMEOUT_MILLIS)
        assertEquals(1, first.destroyCount)
        val second = h1.activeRecognizer!!
        assertTrue(second !== first)
        second.callbacks.onReadyForSpeech()
        assertTrue(h1.driver.isReadyForSpeech)
        second.callbacks.onSegmentResult("Recovered.")
        second.callbacks.onEndOfSegmentedSession()
        assertEquals("Recovered.", h1.transcripts.last())
        assertTrue(h1.failures.isEmpty())

        // Immediate empty onEndOfSegmentedSession before IMMEDIATE_FAILURE_WINDOW_MS also fails over.
        val h2 = Harness()
        assertTrue(h2.driver.start(listOf(h2.maker("broken-segmented"), h2.maker("fallback"))))
        val broken = h2.activeRecognizer!!
        broken.callbacks.onReadyForSpeech()
        h2.clock.advanceBy(100L)
        broken.callbacks.onEndOfSegmentedSession()
        val fallback = h2.activeRecognizer!!
        assertTrue(fallback !== broken)
        h2.clock.advanceBy(0L)
        assertEquals(1, fallback.startCount)
        fallback.callbacks.onFinalResult("Fallback worked.")
        assertEquals("Fallback worked.", h2.transcripts.last())
        assertTrue(h2.failures.isEmpty())
    }

    @Test fun manualStopShortensSettleAfterFinalSegmentArrives() {
        val h = Harness()
        assertTrue(h.driver.start(listOf(h.maker())))
        val rec = h.activeRecognizer!!
        rec.callbacks.onReadyForSpeech()
        rec.callbacks.onPartialResult("Ship it")

        h.driver.stop()
        assertEquals(1, rec.stopCount)
        assertTrue(h.driver.isDictating)

        h.clock.advanceBy(150L)
        rec.callbacks.onSegmentResult("Ship it.")
        assertEquals("Ship it.", h.transcripts.last())
        assertTrue(h.driver.isDictating)

        // Finishes promptly after POST_SEGMENT_SETTLE_MILLIS even if onEndOfSegmentedSession is delayed.
        h.clock.advanceBy(AndroidDictationDriver.POST_SEGMENT_SETTLE_MILLIS)
        assertFalse(h.driver.isDictating)
        assertEquals(listOf(true), h.finished)

        h.clock.advanceBy(AndroidDictationDriver.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)
    }

    @Test fun formatSegmentPunctuatesSegmentsAndPartialOnlyFallbacks() {
        val h = Harness(formatSegment = { DictationFormatter.format(it, locale = java.util.Locale.US) })
        assertTrue(h.driver.start(listOf(h.maker())))
        val rec = h.activeRecognizer!!
        rec.callbacks.onReadyForSpeech()

        // Segment 1 arrives unpunctuated and gets formatted on commit.
        rec.callbacks.onSegmentResult("hey can you check my calendar")
        assertEquals("Hey, can you check my calendar?", h.transcripts.last())

        // Segment 2 only delivers partials before timeout; resume commits the formatted partial.
        rec.callbacks.onPartialResult("also remind me to buy milk")
        rec.callbacks.onError(7 /* ERROR_NO_MATCH */)
        assertTrue(h.driver.isDictating)
        h.clock.advanceBy(AndroidDictationDriver.BUSY_RETRY_DELAY_MILLIS)
        assertEquals(2, rec.startCount)
        rec.callbacks.onError(7 /* ERROR_NO_MATCH */)
        assertFalse(h.driver.isDictating)
        assertEquals("Hey, can you check my calendar? Also, remind me to buy milk.", h.transcripts.last())
    }

    @Test fun cancelDoesNotMutateDraftAndReentrantCancelFinishesOnce() {
        val h1 = Harness(formatSegment = { "$it!" })
        assertTrue(h1.driver.start(listOf(h1.maker())))
        h1.activeRecognizer!!.callbacks.onPartialResult("draft text")
        val countBeforeCancel = h1.transcripts.size
        h1.driver.cancel()
        assertEquals(countBeforeCancel, h1.transcripts.size)
        assertEquals(listOf(true), h1.finished)

        // Re-entrant cancel() invoked from onTranscriptChanged must finish cleanly once.
        val audio = FakeAudioController()
        val suppressor = SpeechCueSuppressor(audio)
        val clock = FakeScheduler()
        val finishes = mutableListOf<Boolean>()
        lateinit var driver: AndroidDictationDriver
        driver = AndroidDictationDriver(
            cueSuppressor = suppressor,
            scheduler = clock.scheduler,
            clockMillis = { clock.nowMillis },
            onTranscriptChanged = { driver.cancel() },
            onStateChanged = { _, _, _ -> },
            onFinished = { finishes += it },
            onFailure = {},
            onFallbackToHermes = { false },
            micUnavailableMessage = { "mic" },
            unavailableMessage = { "unavail" },
            permissionRequiredMessage = { "perm" },
        )
        var rec: FakeRecognizer? = null
        driver.start(listOf(DictationRecognizerMaker("m") { cb -> FakeRecognizer(cb).also { rec = it } }))
        rec!!.callbacks.onFinalResult("hello")
        assertFalse(driver.isDictating)
        assertEquals(listOf(true), finishes)
    }

    @Test fun tryNextSkipsThrowingMakerAndGraceRetryRearmsReadyWatchdog() {
        val h = Harness()
        val throwingMaker = DictationRecognizerMaker("throws") { throw IllegalStateException("bind boom") }
        assertTrue(h.driver.start(listOf(h.maker("first"), throwingMaker, h.maker("third"))))
        val first = h.activeRecognizer!!
        first.callbacks.onError(5 /* ERROR_CLIENT */)
        // Must skip throwingMaker and land on "third".
        val third = h.activeRecognizer!!
        assertTrue(third !== first)
        h.clock.advanceBy(0L)
        assertEquals(1, third.startCount)
        third.callbacks.onReadyForSpeech()
        third.callbacks.onFinalResult("Third worked.")
        assertEquals("Third worked.", h.transcripts.last())

        // GraceRetry after onReadyForSpeech must re-arm the ready watchdog so a hung retry fails over.
        val h2 = Harness()
        assertTrue(h2.driver.start(listOf(h2.maker("flaky"), h2.maker("backup"))))
        val flaky = h2.activeRecognizer!!
        flaky.callbacks.onReadyForSpeech()
        h2.clock.advanceBy(200L)
        flaky.callbacks.onError(7 /* ERROR_NO_MATCH */) // triggers GraceRetry
        h2.clock.advanceBy(AndroidDictationDriver.RESTART_DELAY_MILLIS)
        assertEquals(2, flaky.startCount)
        assertFalse(h2.driver.isReadyForSpeech)
        // Retry hangs without calling onReadyForSpeech -> watchdog fails over to backup.
        h2.clock.advanceBy(AndroidDictationDriver.READY_TIMEOUT_MILLIS)
        val backup = h2.activeRecognizer!!
        assertTrue(backup !== flaky)
        h2.clock.advanceBy(0L)
        backup.callbacks.onFinalResult("Backup worked.")
        assertEquals("Backup worked.", h2.transcripts.last())
    }

    @Test fun keepsListeningWhenRecognizerEndsMidSpeech() {
        val endings: List<(FakeRecognizer) -> Unit> = listOf(
            { rec -> rec.callbacks.onFinalResult("first part") },
            { rec -> rec.callbacks.onError(2 /* ERROR_NETWORK */) },
            { rec -> rec.callbacks.onEndOfSegmentedSession() },
        )
        for (end in endings) {
            val h = Harness()
            assertTrue(h.driver.start(listOf(h.maker())))
            val rec = h.activeRecognizer!!
            rec.callbacks.onReadyForSpeech()
            rec.callbacks.onPartialResult("first part")
            assertTrue(h.driver.isReadyForSpeech)
            end(rec)

            assertTrue(h.driver.isDictating)
            assertTrue(h.driver.isCapturing)
            assertTrue(h.driver.isReadyForSpeech)
            assertTrue(h.failures.isEmpty())

            h.clock.advanceBy(AndroidDictationDriver.BUSY_RETRY_DELAY_MILLIS)
            assertEquals(2, rec.startCount)
            assertTrue(h.driver.isDictating)

            rec.callbacks.onPartialResult("second part")
            assertTrue(h.transcripts.last().contains("first part"))
            assertTrue(h.transcripts.last().contains("second part"))
        }
    }

    @Test fun resumedSessionThatKeepsFailingStopsWithAMessage() {
        val h = Harness()
        assertTrue(h.driver.start(listOf(h.maker())))
        val rec = h.activeRecognizer!!
        rec.callbacks.onReadyForSpeech()
        rec.callbacks.onPartialResult("first part")
        rec.callbacks.onError(2 /* ERROR_NETWORK */)
        assertTrue(h.driver.isDictating)

        repeat(DictationErrorPolicy.MAX_TRANSIENT_RETRIES + 1) {
            h.clock.advanceBy(AndroidDictationDriver.BUSY_RETRY_DELAY_MILLIS)
            assertTrue(h.driver.isDictating)
            rec.callbacks.onReadyForSpeech()
            rec.callbacks.onError(2 /* ERROR_NETWORK */)
        }

        assertFalse(h.driver.isDictating)
        assertEquals(listOf("dictation-unavailable"), h.failures)
        assertEquals(listOf(true), h.finished)
        assertTrue(h.transcripts.last().contains("first part"))
    }

    @Test fun resumedSessionThatNeverGetsReadyStopsWithAMessage() {
        val h = Harness()
        assertTrue(h.driver.start(listOf(h.maker())))
        val rec = h.activeRecognizer!!
        rec.callbacks.onReadyForSpeech()
        rec.callbacks.onPartialResult("first part")
        rec.callbacks.onFinalResult("first part")
        assertTrue(h.driver.isDictating)

        h.clock.advanceBy(AndroidDictationDriver.RESTART_DELAY_MILLIS + AndroidDictationDriver.READY_TIMEOUT_MILLIS)

        assertFalse(h.driver.isDictating)
        assertEquals(2, rec.startCount)
        assertEquals(listOf("dictation-unavailable"), h.failures)
        assertEquals(listOf(true), h.finished)
        assertTrue(h.transcripts.last().contains("first part"))
    }

    @Test fun stopDuringResumeGapDoesNotRestart() {
        val h = Harness()
        assertTrue(h.driver.start(listOf(h.maker())))
        val rec = h.activeRecognizer!!
        rec.callbacks.onReadyForSpeech()
        rec.callbacks.onPartialResult("first part")
        rec.callbacks.onFinalResult("first part")
        assertTrue(h.driver.isDictating)

        h.driver.stop()
        h.clock.advanceBy(AndroidDictationDriver.SETTLE_MILLIS)

        assertEquals(1, rec.startCount)
        assertFalse(h.driver.isDictating)
        assertEquals(listOf(true), h.finished)
    }
}
