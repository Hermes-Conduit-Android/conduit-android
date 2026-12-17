package app.conduit.android.voice

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WakeControllerTest {
    private class FakeAudioController : AudioStreamController {
        val muted = mutableSetOf<Int>()
        val events = mutableListOf<String>()

        override fun isStreamMuted(stream: Int): Boolean = stream in muted
        override fun streamVolume(stream: Int): Int = 8
        override fun muteStream(stream: Int) {
            if (muted.isEmpty()) events += "mute"
            muted += stream
        }
        override fun unmuteStream(stream: Int) {
            muted -= stream
            if (muted.isEmpty()) events += "unmute"
        }
    }

    private class FakeWakeRecognizer(
        val name: String,
        private val events: MutableList<String>,
        private val isMuted: () -> Boolean,
    ) : WakeRecognizer {
        var listener: RecognitionListener? = null
        val intents = mutableListOf<Intent>()
        var startCount = 0
        var stopCount = 0
        var cancelCount = 0
        var destroyCount = 0
        var mutedOnLastStop = false

        override fun setRecognitionListener(listener: RecognitionListener?) {
            this.listener = listener
        }

        override fun startListening(intent: Intent) {
            startCount++
            intents += intent
            events += "start:$name"
        }

        override fun stopListening() {
            stopCount++
            mutedOnLastStop = isMuted()
            events += "stop:$name"
        }

        override fun cancel() {
            cancelCount++
            events += "cancel:$name"
        }

        override fun destroy() {
            destroyCount++
            events += "destroy:$name"
        }
    }

    private class Harness(makerNames: List<String> = listOf("primary")) {
        val app: Application = RuntimeEnvironment.getApplication()
        val prefs = VoicePrefs(app)
        val audio = FakeAudioController()
        val suppressor = SpeechCueSuppressor(audio)
        val created = mutableListOf<FakeWakeRecognizer>()
        val controller: WakeController
        private val activityController = Robolectric.buildActivity(Activity::class.java)

        init {
            shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
            prefs.setWakePhrases("default", listOf("Hey Hermes"))
            controller = WakeController(
                app = app,
                prefs = prefs,
                profile = { "default" },
                cueSuppressor = suppressor,
                makers = {
                    makerNames.map { name ->
                        name to {
                            FakeWakeRecognizer(name, audio.events) { suppressor.isSuppressed }
                                .also { created += it }
                        }
                    }
                },
                recognitionAvailable = { true },
            )
        }

        fun startForeground(): FakeWakeRecognizer {
            activityController.create().start()
            shadowOf(Looper.getMainLooper()).idle()
            return created.last()
        }

        fun advanceMs(millis: Long) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
        }
    }

    @Before
    fun clearLogs() {
        ShadowLog.clear()
    }

    @Test
    fun `proactive segment end mutes before stopListening and keeps audio muted through restart`() {
        val h = Harness()
        val rec = h.startForeground()

        assertTrue(h.suppressor.isSuppressed)
        assertEquals(1, rec.startCount)
        assertEquals(
            RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
            rec.intents.single().getStringExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION),
        )

        rec.listener!!.onReadyForSpeech(null)
        // Audio stays suppressed past the start chime tail and up to just before PROACTIVE_END_MILLIS.
        h.advanceMs(WakeController.CHIME_TAIL_MILLIS + 1_000L)
        assertTrue(h.suppressor.isSuppressed)
        assertEquals(0, rec.stopCount)

        h.advanceMs(WakeController.PROACTIVE_END_MILLIS - WakeController.CHIME_TAIL_MILLIS - 1_001L)
        assertEquals(0, rec.stopCount)

        // At PROACTIVE_END_MILLIS (24 400 ms), WakeController stops the recognizer while muted.
        h.advanceMs(1L)
        assertEquals(1, rec.stopCount)
        assertTrue(rec.mutedOnLastStop)
        assertTrue(h.audio.events.indexOf("mute") < h.audio.events.indexOf("stop:primary"))
        assertFalse("unmute" in h.audio.events)

        // Recognizer finishes the segment 50 ms later: logs suppressedAt < sinceReady and restarts in 300 ms.
        h.advanceMs(50L)
        rec.listener!!.onEndOfSegmentedSession()
        val segmentLog = ShadowLog.getLogsForTag(VOICE_LOG_TAG)
            .map { it.msg }
            .lastOrNull { it.startsWith("wake segment end ") }
        assertNotNull(segmentLog)
        val match = Regex("wake segment end sinceReady=(\\d+) suppressedAt=(-?\\d+)").matchEntire(segmentLog!!)
        assertNotNull("unexpected log: $segmentLog", match)
        val sinceReady = match!!.groupValues[1].toLong()
        val suppressedAt = match.groupValues[2].toLong()
        assertTrue("expected suppressedAt ($suppressedAt) < sinceReady ($sinceReady)", suppressedAt < sinceReady)

        // Still muted through the 300 ms restart delay and into the reused next session.
        h.advanceMs(299L)
        assertEquals(1, rec.startCount)
        assertTrue(h.suppressor.isSuppressed)

        h.advanceMs(1L)
        assertEquals(1, h.created.size)
        assertEquals(2, rec.startCount)
        assertTrue(h.suppressor.isSuppressed)
        assertFalse("unmute" in h.audio.events)
    }

    @Test
    fun `onEndOfSpeech does not unmute and active speech defers proactive stop until speech ends`() {
        val h = Harness()
        val rec = h.startForeground()
        rec.listener!!.onReadyForSpeech(null)

        // Utterance mid-segment must not unmute audio after onEndOfSpeech.
        h.advanceMs(5_000L)
        rec.listener!!.onBeginningOfSpeech()
        h.advanceMs(1_500L)
        rec.listener!!.onEndOfSpeech()
        h.advanceMs(WakeController.CHIME_TAIL_MILLIS + 500L)
        assertTrue(h.suppressor.isSuppressed)
        assertFalse("unmute" in h.audio.events)

        // Speech active across PROACTIVE_END_MILLIS is not cut off; stopListening fires on onEndOfSpeech.
        h.advanceMs(WakeController.PROACTIVE_END_MILLIS - 7_600L - 200L)
        rec.listener!!.onBeginningOfSpeech()
        h.advanceMs(500L)
        assertEquals(0, rec.stopCount)

        rec.listener!!.onEndOfSpeech()
        assertEquals(1, rec.stopCount)
        assertTrue(rec.mutedOnLastStop)
        assertTrue(h.suppressor.isSuppressed)
    }

    @Test
    fun `watchdog is derived from profile and re-armed by onBeginningOfSpeech`() {
        assertEquals(
            SpeechRecognizerProfile.Wake.minimumLengthMillis +
                SpeechRecognizerProfile.Wake.completeSilenceMillis + 5_000L,
            WakeController.CYCLE_TIMEOUT_MILLIS,
        )

        val h = Harness(makerNames = listOf("first", "second"))
        val first = h.startForeground()
        first.listener!!.onReadyForSpeech(null)

        // Speech starts at t = 6 s and stays active so proactive end is deferred.
        h.advanceMs(6_000L)
        first.listener!!.onBeginningOfSpeech()

        // Past the old 30 s timeout and past 55 s from ready, the re-armed watchdog has not fired.
        h.advanceMs(WakeController.CYCLE_TIMEOUT_MILLIS - 1L)
        assertEquals(1, h.created.size)
        assertEquals(0, first.destroyCount)

        // 1 ms later (55 s after onBeginningOfSpeech), the unproven maker stalls and switches to "second".
        h.advanceMs(1L)
        assertEquals(1, first.destroyCount)
        assertTrue(h.suppressor.isSuppressed)

        // After the 1 500 ms backoff, the fallback maker starts while audio stayed muted throughout.
        h.advanceMs(1_500L)
        assertEquals(2, h.created.size)
        assertEquals("second", h.created[1].name)
        assertEquals(1, h.created[1].startCount)
        assertFalse("unmute" in h.audio.events)
    }

    @Test
    fun `audio restores only on end or after the last maker fails`() {
        val h = Harness(makerNames = listOf("only"))
        val rec = h.startForeground()
        rec.listener!!.onReadyForSpeech(null)

        // Exhaust the only maker with immediate errors -> fail() with no next maker calls end().
        repeat(WakeController.MAXIMUM_FAILURES) { attempt ->
            val current = h.created.last()
            current.listener!!.onError(SpeechRecognizer.ERROR_AUDIO)
            if (attempt < WakeController.MAXIMUM_FAILURES - 1) {
                // Still muted during retry backoff.
                h.advanceMs(1_500L)
                assertTrue(h.suppressor.isSuppressed)
            }
        }
        // Kept muted through the teardown chime tail, then restored.
        h.advanceMs(WakeController.CHIME_TAIL_MILLIS - 1L)
        assertTrue(h.suppressor.isSuppressed)
        h.advanceMs(1L)
        assertFalse(h.suppressor.isSuppressed)

        // Restart wake, then hold microphone (end() path) -> restores after CHIME_TAIL_MILLIS.
        h.controller.refresh()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(h.suppressor.isSuppressed)

        h.controller.microphoneHeld = true
        shadowOf(Looper.getMainLooper()).idle()
        h.advanceMs(WakeController.CHIME_TAIL_MILLIS - 1L)
        assertTrue(h.suppressor.isSuppressed)
        h.advanceMs(1L)
        assertFalse(h.suppressor.isSuppressed)
    }

    @Test
    fun `non-segmented recognizer timeout logs suppressedAt before segment end and stays muted`() {
        val h = Harness()
        val rec = h.startForeground()
        rec.listener!!.onReadyForSpeech(null)

        // Simulate a recognizer that ignores EXTRA_SEGMENTED_SESSION and times out at 5 s.
        h.advanceMs(5_000L)
        rec.listener!!.onError(SpeechRecognizer.ERROR_NO_MATCH)

        val segmentLog = ShadowLog.getLogsForTag(VOICE_LOG_TAG)
            .map { it.msg }
            .lastOrNull { it.startsWith("wake segment end ") }
        assertNotNull(segmentLog)
        val match = Regex("wake segment end sinceReady=(\\d+) suppressedAt=(-?\\d+)").matchEntire(segmentLog!!)
        assertNotNull("unexpected log: $segmentLog", match)
        assertTrue(match!!.groupValues[2].toLong() < match.groupValues[1].toLong())

        h.advanceMs(300L)
        assertEquals(2, rec.startCount)
        assertTrue(h.suppressor.isSuppressed)
        assertFalse("unmute" in h.audio.events)
    }

    @Test
    fun `wake phrase match stops listener and restores audio after chime tail`() {
        val h = Harness()
        val rec = h.startForeground()
        rec.listener!!.onReadyForSpeech(null)

        val results = Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("hey hermes"))
        }
        rec.listener!!.onSegmentResults(results)

        assertEquals(1, rec.destroyCount)
        h.advanceMs(WakeController.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)
    }
}
