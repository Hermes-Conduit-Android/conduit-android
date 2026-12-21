package app.conduit.android.voice

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Handler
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

    private class FakeOtherAudioMonitor(var playing: Boolean = false) : OtherAudioMonitor {
        var startCount = 0
        var stopCount = 0
        var failNextStart = false
        var active = false
            private set
        var listener: ((Boolean) -> Unit)? = null
            private set

        override fun isPlaying(): Boolean = playing

        override fun start(handler: Handler, onChanged: (Boolean) -> Unit): Boolean {
            startCount++
            if (failNextStart) {
                failNextStart = false
                return false
            }
            active = true
            listener = onChanged
            return true
        }

        override fun stop() {
            stopCount++
            active = false
            listener = null
        }

        fun emit(nowPlaying: Boolean) {
            playing = nowPlaying
            listener?.invoke(nowPlaying)
        }
    }

    private class MultiWindowActivity : Activity() {
        override fun isInMultiWindowMode(): Boolean = true
    }

    private class Harness(
        makerNames: List<String> = listOf("primary"),
        initialOtherAudioPlaying: Boolean = false,
        multiWindow: Boolean = false,
    ) {
        val app: Application = RuntimeEnvironment.getApplication()
        val prefs = VoicePrefs(app)
        val audio = FakeAudioController()
        val suppressor = SpeechCueSuppressor(audio)
        val otherAudio = FakeOtherAudioMonitor(initialOtherAudioPlaying)
        val created = mutableListOf<FakeWakeRecognizer>()
        val controller: WakeController
        val activityController = if (multiWindow) {
            Robolectric.buildActivity(MultiWindowActivity::class.java)
        } else {
            Robolectric.buildActivity(Activity::class.java)
        }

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
                otherAudio = otherAudio,
            )
        }

        fun startForegroundOrNull(): FakeWakeRecognizer? {
            activityController.create().start().resume()
            shadowOf(Looper.getMainLooper()).idle()
            return created.lastOrNull()
        }

        fun startForeground(): FakeWakeRecognizer = checkNotNull(startForegroundOrNull())

        fun stopForeground() {
            activityController.pause()
            shadowOf(Looper.getMainLooper()).idle()
        }

        fun restartForeground() {
            activityController.resume()
            shadowOf(Looper.getMainLooper()).idle()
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

    @Test
    fun `media already playing keeps wake disarmed without acquiring mute lease`() {
        val h = Harness(initialOtherAudioPlaying = true)
        val rec = h.startForegroundOrNull()

        assertEquals(null, rec)
        assertTrue(h.created.isEmpty())
        assertFalse(h.suppressor.isSuppressed)
        assertTrue(h.audio.events.isEmpty())
        assertTrue(h.otherAudio.active)
        assertEquals(1, h.otherAudio.startCount)
    }

    @Test
    fun `media starting during wake yields and releases suppression then rearms once stopped`() {
        val h = Harness()
        val first = h.startForeground()
        first.listener!!.onReadyForSpeech(null)
        assertTrue(h.suppressor.isSuppressed)

        // Media starts: wake tears down the recognizer and releases suppression after CHIME_TAIL_MILLIS.
        h.otherAudio.emit(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, first.destroyCount)
        h.advanceMs(WakeController.CHIME_TAIL_MILLIS - 1L)
        assertTrue(h.suppressor.isSuppressed)
        h.advanceMs(1L)
        assertFalse(h.suppressor.isSuppressed)

        // Redundant false/true noise does not duplicate monitors or re-arm while playing.
        h.otherAudio.emit(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, h.created.size)
        assertEquals(1, h.otherAudio.startCount)

        // Media stops: wake rearms exactly once.
        h.otherAudio.emit(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, h.created.size)
        assertEquals(1, h.created[1].startCount)
        assertTrue(h.suppressor.isSuppressed)

        // Duplicate false notification is a no-op.
        h.otherAudio.emit(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, h.created.size)
        assertEquals(1, h.created[1].startCount)
    }

    @Test
    fun `media starting during pending restart cancels restart and releases suppression`() {
        val h = Harness()
        val first = h.startForeground()
        first.listener!!.onReadyForSpeech(null)

        // Trigger a 300 ms restart delay (recognizer reused, still muted).
        h.advanceMs(5_000L)
        first.listener!!.onError(SpeechRecognizer.ERROR_NO_MATCH)
        assertTrue(h.suppressor.isSuppressed)

        // Media starts during the pending restart window.
        h.otherAudio.emit(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, first.destroyCount)

        // Past both the restart delay and chime tail, no restart fired and audio is restored.
        h.advanceMs(WakeController.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)
        assertEquals(1, h.created.size)
        assertEquals(1, first.startCount)

        // Media stops before a fresh session begins -> arms cleanly once.
        h.otherAudio.emit(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, h.created.size)
        assertEquals(1, h.created[1].startCount)
    }

    @Test
    fun `media stopping during teardown chime tail rearms cleanly without unmuting`() {
        val h = Harness()
        val first = h.startForeground()
        first.listener!!.onReadyForSpeech(null)

        h.otherAudio.emit(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, first.destroyCount)

        // Media stops 100 ms later while CHIME_TAIL_MILLIS is still pending.
        h.advanceMs(100L)
        h.otherAudio.emit(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, h.created.size)
        assertTrue(h.suppressor.isSuppressed)

        // After the original chime tail elapses, suppression remains held for the new session.
        h.advanceMs(WakeController.CHIME_TAIL_MILLIS)
        assertTrue(h.suppressor.isSuppressed)
    }

    @Test
    fun `backgrounding, mic hold, missing phrase, and revoked permission stop monitoring and prevent rearm`() {
        val h = Harness()
        val rec = h.startForeground()
        assertTrue(h.otherAudio.active)

        // Save the callback before stop() clears it to verify stale callbacks are ignored.
        val staleListener = h.otherAudio.listener!!

        // Backgrounding stops monitoring and yields.
        h.stopForeground()
        assertFalse(h.otherAudio.active)
        assertEquals(1, h.otherAudio.stopCount)
        assertEquals(1, rec.destroyCount)
        h.advanceMs(WakeController.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)

        staleListener(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, h.created.size)
        assertFalse(h.suppressor.isSuppressed)

        // Return to foreground with media playing: waits without arming.
        h.otherAudio.playing = true
        h.restartForeground()
        assertEquals(1, h.created.size)
        assertTrue(h.otherAudio.active)
        assertFalse(h.suppressor.isSuppressed)

        // Explicit microphone ownership stops monitoring; stopping media does not arm wake.
        h.controller.microphoneHeld = true
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(h.otherAudio.active)
        h.otherAudio.playing = false
        h.controller.refresh()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, h.created.size)
        assertFalse(h.suppressor.isSuppressed)

        // Releasing mic while media is stopped re-arms once.
        h.controller.microphoneHeld = false
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, h.created.size)
        assertTrue(h.otherAudio.active)

        // Clearing wake phrases stops monitoring and disarms.
        h.prefs.setWakePhrases("default", emptyList())
        h.controller.refresh()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(h.otherAudio.active)
        assertEquals(1, h.created[1].destroyCount)
        h.advanceMs(WakeController.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)

        // Restoring wake phrase without RECORD_AUDIO permission stays disarmed.
        h.prefs.setWakePhrases("default", listOf("Hey Hermes"))
        shadowOf(h.app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        h.controller.refresh()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(h.otherAudio.active)
        assertEquals(2, h.created.size)
    }

    @Test
    fun `repeated playback transitions stay balanced without duplicate monitors`() {
        val h = Harness()
        h.startForeground()

        repeat(4) {
            h.otherAudio.emit(true)
            shadowOf(Looper.getMainLooper()).idle()
            h.advanceMs(WakeController.CHIME_TAIL_MILLIS)
            assertFalse(h.suppressor.isSuppressed)

            h.otherAudio.emit(false)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(h.suppressor.isSuppressed)
        }

        assertEquals(1, h.otherAudio.startCount)
        assertEquals(0, h.otherAudio.stopCount)
        assertEquals(5, h.created.size)
    }

    @Test
    fun `live playback check before arming prevents starting if audio resumed between refreshes`() {
        val h = Harness(initialOtherAudioPlaying = true)
        h.startForegroundOrNull()
        assertTrue(h.created.isEmpty())

        // Simulate monitor reporting stopped, but live probe already sees playback again when refresh runs.
        h.otherAudio.emit(false)
        h.otherAudio.playing = true
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(h.created.isEmpty())
        assertFalse(h.suppressor.isSuppressed)
    }

    @Test
    fun `repeated active-media callbacks do not postpone mute lease restoration`() {
        val h = Harness()
        val first = h.startForeground()
        first.listener!!.onReadyForSpeech(null)
        assertTrue(h.suppressor.isSuppressed)

        h.otherAudio.emit(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, first.destroyCount)

        // Repeated playback updates while media remains active must not reset CHIME_TAIL_MILLIS.
        h.advanceMs(WakeController.CHIME_TAIL_MILLIS - 100L)
        h.otherAudio.emit(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(h.suppressor.isSuppressed)

        h.advanceMs(99L)
        h.otherAudio.emit(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(h.suppressor.isSuppressed)

        h.advanceMs(1L)
        assertFalse(h.suppressor.isSuppressed)
    }

    @Test
    fun `non-media playback callbacks do not rearm an exhausted recognizer`() {
        val h = Harness(makerNames = listOf("only"))
        h.startForeground()

        repeat(WakeController.MAXIMUM_FAILURES) { attempt ->
            val current = h.created.last()
            current.listener!!.onError(SpeechRecognizer.ERROR_AUDIO)
            if (attempt < WakeController.MAXIMUM_FAILURES - 1) {
                h.advanceMs(1_500L)
            }
        }
        h.advanceMs(WakeController.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)
        val exhaustedCount = h.created.size

        // Unrelated/non-media config changes keep media playback false and must not rearm wake.
        h.otherAudio.emit(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(exhaustedCount, h.created.size)
        assertFalse(h.suppressor.isSuppressed)
    }

    @Test
    fun `failed callback registration is retried on next refresh`() {
        val h = Harness()
        h.otherAudio.failNextStart = true
        val rec = h.startForeground()

        assertEquals(1, h.otherAudio.startCount)
        assertFalse(h.otherAudio.active)
        assertEquals(1, rec.startCount)

        h.controller.refresh()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, h.otherAudio.startCount)
        assertTrue(h.otherAudio.active)
    }

    @Test
    fun `stale callback queued before re-registration cannot stop new wake session`() {
        val h = Harness()
        val first = h.startForeground()
        val staleCallback = h.otherAudio.listener!!

        // Backgrounding unregisters monitoring; returning to foreground starts a new registration and session.
        h.stopForeground()
        assertEquals(1, first.destroyCount)
        h.advanceMs(WakeController.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)

        h.restartForeground()
        assertEquals(2, h.created.size)
        val second = h.created[1]
        assertTrue(h.suppressor.isSuppressed)

        // A playback-start callback queued by the earlier registration must be ignored.
        staleCallback(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, second.destroyCount)
        assertTrue(h.suppressor.isSuppressed)
    }

    @Test
    fun `media starting during long restart backoff preserves remaining stop-chime tail`() {
        val h = Harness(makerNames = listOf("first", "second"))
        val first = h.startForeground()
        first.listener!!.onReadyForSpeech(null)

        // Immediate ERROR_AUDIO triggers restart(1_500), destroying "first" without scheduling restore yet.
        first.listener!!.onError(SpeechRecognizer.ERROR_AUDIO)
        assertEquals(1, first.destroyCount)
        assertTrue(h.suppressor.isSuppressed)

        // Media starts 100 ms after teardown -> keeps suppression for the remaining 500 ms tail.
        h.advanceMs(100L)
        h.otherAudio.emit(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(h.suppressor.isSuppressed)

        h.advanceMs(WakeController.CHIME_TAIL_MILLIS - 101L)
        assertTrue(h.suppressor.isSuppressed)
        h.advanceMs(1L)
        assertFalse(h.suppressor.isSuppressed)

        // Second cycle: media starts after the 600 ms tail has already elapsed -> restores immediately.
        h.otherAudio.emit(false)
        shadowOf(Looper.getMainLooper()).idle()
        val second = h.created.last()
        assertTrue(h.suppressor.isSuppressed)
        second.listener!!.onError(SpeechRecognizer.ERROR_AUDIO)
        assertEquals(1, second.destroyCount)

        h.advanceMs(WakeController.CHIME_TAIL_MILLIS)
        h.otherAudio.emit(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(h.suppressor.isSuppressed)
    }

    @Test
    fun `refresh while already yielded or ineligible does not postpone mute restoration`() {
        val h = Harness()
        val first = h.startForeground()
        first.listener!!.onReadyForSpeech(null)

        h.otherAudio.emit(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, first.destroyCount)

        // Refresh at +400 ms while media is active must not push restore beyond the original +600 ms.
        h.advanceMs(WakeController.CHIME_TAIL_MILLIS - 200L)
        h.controller.refresh()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(h.suppressor.isSuppressed)

        // Also while ineligible during the tail.
        h.controller.microphoneHeld = true
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(h.suppressor.isSuppressed)

        h.advanceMs(199L)
        assertTrue(h.suppressor.isSuppressed)
        h.advanceMs(1L)
        assertFalse(h.suppressor.isSuppressed)
    }

    @Test
    fun `started without resumed does not arm and pause yields before stop`() {
        val h = Harness()
        h.activityController.create().start()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(h.created.isEmpty())
        assertFalse(h.suppressor.isSuppressed)
        assertFalse(h.otherAudio.active)

        h.activityController.resume()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, h.created.size)
        assertTrue(h.suppressor.isSuppressed)
        assertTrue(h.otherAudio.active)

        // Pausing yields immediately without waiting for onStop().
        h.activityController.pause()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, h.created[0].destroyCount)
        assertFalse(h.otherAudio.active)
        h.advanceMs(WakeController.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)
    }

    @Test
    fun `multi-resume top-resumed loss yields and regain respects active media`() {
        val h = Harness()
        val first = h.startForeground()
        first.listener!!.onReadyForSpeech(null)
        assertTrue(h.suppressor.isSuppressed)

        // Another app becomes top-resumed in split-screen/multi-window while Conduit stays resumed.
        h.controller.onTopResumedChanged(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, first.destroyCount)
        assertFalse(h.otherAudio.active)
        h.advanceMs(WakeController.CHIME_TAIL_MILLIS)
        assertFalse(h.suppressor.isSuppressed)

        // Media starts in the other split-screen app; returning focus to Conduit keeps wake deferred.
        h.otherAudio.playing = true
        h.controller.onTopResumedChanged(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, h.created.size)
        assertTrue(h.otherAudio.active)
        assertFalse(h.suppressor.isSuppressed)

        // Media stops while Conduit is top-resumed -> wake re-arms once.
        h.otherAudio.emit(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, h.created.size)
        assertTrue(h.suppressor.isSuppressed)
    }

    @Test
    fun `multi-window unfocused resume stays disarmed until top-resumed`() {
        val h = Harness(multiWindow = true)
        val rec = h.startForegroundOrNull()
        assertEquals(null, rec)
        assertTrue(h.created.isEmpty())
        assertFalse(h.suppressor.isSuppressed)
        assertFalse(h.otherAudio.active)

        h.controller.onTopResumedChanged(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, h.created.size)
        assertTrue(h.suppressor.isSuppressed)
        assertTrue(h.otherAudio.active)
    }

    @Test
    fun `pauseForReadAloud waits for stop chime tail before firing and preserves user mute`() {
        val h = Harness()
        val userMutedStream = android.media.AudioManager.STREAM_NOTIFICATION
        h.audio.muted += userMutedStream
        val rec = h.startForeground()
        rec.listener!!.onReadyForSpeech(null)
        assertTrue(h.suppressor.isSuppressed)
        assertTrue(android.media.AudioManager.STREAM_MUSIC in h.audio.muted)

        var ready = false
        var mutedOnReady = true
        h.controller.pauseForReadAloud {
            ready = true
            mutedOnReady = h.suppressor.isSuppressed
            h.audio.events += "readAloudStart"
        }

        // Wake stopped immediately, but onReady waits for the 600 ms stop-chime tail.
        assertEquals(1, rec.destroyCount)
        assertFalse(h.otherAudio.active)
        assertFalse(ready)
        assertTrue(h.suppressor.isSuppressed)

        h.advanceMs(WakeController.CHIME_TAIL_MILLIS - 1L)
        assertFalse(ready)
        assertTrue(h.suppressor.isSuppressed)

        h.advanceMs(1L)
        assertTrue(ready)
        assertFalse(mutedOnReady)
        assertTrue(userMutedStream in h.audio.muted)
        assertFalse(android.media.AudioManager.STREAM_MUSIC in h.audio.muted)
        assertTrue(h.audio.events.indexOf("unmute") < h.audio.events.indexOf("readAloudStart"))

        // Wake stays paused even on refresh until Read Aloud releases it.
        h.controller.refresh()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, h.created.size)

        h.controller.resumeFromReadAloud()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, h.created.size)
        assertTrue(h.suppressor.isSuppressed)
        assertTrue(h.otherAudio.active)
    }

    @Test
    fun `pauseForReadAloud fires immediately when wake is idle and reuses remaining tail`() {
        val h = Harness()
        var immediateReady = false
        h.controller.pauseForReadAloud { immediateReady = true }
        assertTrue(immediateReady)
        h.controller.resumeFromReadAloud()

        val first = h.startForeground()
        first.listener!!.onReadyForSpeech(null)
        h.otherAudio.emit(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, first.destroyCount)

        h.advanceMs(WakeController.CHIME_TAIL_MILLIS - 200L)
        var tailReady = false
        h.controller.pauseForReadAloud { tailReady = true }
        assertFalse(tailReady)
        h.advanceMs(199L)
        assertFalse(tailReady)
        h.advanceMs(1L)
        assertTrue(tailReady)
        assertFalse(h.suppressor.isSuppressed)
    }

    @Test
    fun `resumeFromReadAloud during stop chime tail cancels callback and resumes wake`() {
        val h = Harness()
        val first = h.startForeground()
        first.listener!!.onReadyForSpeech(null)

        var ready = false
        h.controller.pauseForReadAloud { ready = true }
        assertEquals(1, first.destroyCount)

        h.advanceMs(100L)
        h.controller.resumeFromReadAloud()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, h.created.size)

        h.advanceMs(WakeController.CHIME_TAIL_MILLIS)
        assertFalse(ready)
        assertTrue(h.suppressor.isSuppressed)
    }
}
