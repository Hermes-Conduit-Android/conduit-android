package app.conduit.android.voice

import android.app.Application
import android.media.AudioTrack
import android.os.Looper
import android.speech.tts.TextToSpeech
import app.conduit.android.data.VoiceBackend
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.ShadowTextToSpeech

/** Plays only when told ([play]), so that a position stays where a test put it. */
@Implements(AudioTrack::class)
class HeldAudioTrack : ShadowAudioTrack() {
    private var written = 0
    private var head = 0
    @Implementation override fun native_write_byte(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int, format: Int, isBlocking: Boolean): Int =
        synchronized(this) { minOf(sizeInBytes, (BUFFER - (written - head)) * 2).also { written += it / 2 } }
    @Implementation override fun getPlaybackHeadPosition(): Int = synchronized(this) { head }
    @Implementation override fun flush() = synchronized(this) { written = 0; head = 0 }
    @Implementation override fun play() { latest = this; super.play() }

    companion object {
        const val RATE = 8_000
        private const val BUFFER = 800
        @Volatile private var latest: HeldAudioTrack? = null
        fun reset() { latest = null }

        fun play(ms: Int) {
            var left = ms * RATE / 1000
            waitUntil("$ms ms to play") {
                latest?.run { synchronized(this) { val n = minOf(left, written - head); head += n; left -= n } }
                left == 0
            }
        }

        fun waitUntil(what: String, condition: () -> Boolean) {
            val limit = System.nanoTime() + 5_000_000_000L
            while (!condition()) {
                check(System.nanoTime() < limit) { "Waited too long: $what" }
                shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(1)
            }
        }
    }
}

/** A Hermes whose audio arrives when told ([arrive]), until [whole]. */
internal class PcmHermes : VoiceBackend {
    private lateinit var pcm: (ByteArray, Int) -> Unit
    lateinit var discard: () -> Boolean
    var started: (() -> Boolean)? = null
    var whole = CompletableDeferred<Boolean>()
    fun arrive(seconds: Int) = repeat(seconds) { pcm(ByteArray(HeldAudioTrack.RATE * 2), HeldAudioTrack.RATE) }
    override suspend fun transcribe(dataUrl: String) = ""
    override suspend fun speak(text: String) = byteArrayOf(1, 2, 3, 4)
    override suspend fun openSpeechStream(
        output: VoiceSpeechOutput, fallsBackToOnDevice: Boolean, onStart: (Int) -> Unit,
        onPcm16: (ByteArray, Int) -> Unit, onEncodedAudio: suspend (ByteArray) -> Unit,
        openOnDevice: () -> VoiceSpeechStream, hasStartedPlayback: (() -> Boolean)?, onDiscardPendingAudio: () -> Boolean,
    ): VoiceSpeechStream {
        pcm = onPcm16; discard = onDiscardPendingAudio; started = hasStartedPlayback; whole = CompletableDeferred()
        return object : VoiceSpeechStream {
            override suspend fun append(text: String) {}
            override suspend fun finish() = whole.await()
            override fun cancel() { whole.cancel() }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HeldAudioTrack::class])
class ReadAloudSeekTest {
    private val app = RuntimeEnvironment.getApplication()
    private val hermes = PcmHermes()
    private val prefs = VoicePrefs(app).apply { speechOutput = VoiceSpeechOutput.Hermes; readRepliesAloud = true }
    private val controller = ReadAloudController(app, prefs) { hermes }
    private val replies = ReplyPlayback(app) {}.also { controller.replies = it }

    @After fun tearDown() { controller.release(); HeldAudioTrack.reset(); ShadowMediaPlayer.resetStaticState(); ShadowTextToSpeech.reset(); SpeechLength.forget() }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun keepers() = Thread.getAllStackTraces().keys.count { it.name.startsWith("conduit-read-aloud") }
    private fun assertNothingKept() {
        HeldAudioTrack.waitUntil("the threads to end") { keepers() == 0 }
        assertEquals(emptyList<String>(), app.cacheDir.list().orEmpty().toList())
    }
    /** Hermes has sent [seconds], of which the first five were heard. */
    private fun reading(seconds: Int = 40) {
        controller.stop(); HeldAudioTrack.reset()
        controller.toggle("m1", "A long answer."); idle()
        hermes.arrive(seconds); HeldAudioTrack.play(5_000)
        controller.togglePauseIfPreparing()
    }
    /** The track's marker, which tells of the first sound, isn't faked. */
    private fun ReadAloudController.togglePauseIfPreparing() { if (state is ReadAloudController.State.Preparing) { togglePause(); togglePause() } }

    /** Everything shown from the tap on, in the app and in the media controls. */
    private fun shown() = replies.now.value.also { assertEquals(it.progress, controller.progress) }.progress!!
    /** 100 letters, so 6.5 seconds, shown as 7. */
    private val hundred = "All of it. ".repeat(10).take(100)

    @Test fun `the length is there from the tap on, estimated until all has arrived`() {
        var ready: () -> Unit = {}
        controller.pauseWake = { ready = it }
        controller.toggle("m1", hundred)
        fun assertWaits() = shown().run { assertEquals(0L, positionMs); assertEquals(7_000L, durationMs); assertTrue(estimated); assertEquals(0L, reachMs); assertEquals(0f, speed) }
        assertWaits(); assertEquals(ReplyState.Preparing, replies.now.value.state)
        ready(); idle(); assertWaits(); controller.skip(forward = true); assertWaits()
        hermes.arrive(5); HeldAudioTrack.play(1_000); controller.togglePauseIfPreparing()
        assertEquals(1_000L, controller.positionMs)
        shown().run { assertEquals(7_000L, durationMs); assertTrue(estimated); assertEquals(5_000L, reachMs); assertEquals(1f, speed) }
        hermes.arrive(5); idle(); assertTrue(shown().durationMs!! in 10_000L..12_000L); assertTrue(shown().estimated)
    }

    @Test fun `it learns the voice's pace, each voice's own`() {
        controller.toggle("m1", hundred); idle(); hermes.arrive(12); HeldAudioTrack.play(1_000); hermes.whole.complete(true)
        HeldAudioTrack.waitUntil("the length") { controller.progress?.estimated == false }
        assertEquals(12_000L, shown().durationMs)
        controller.toggle("m2", hundred); assertEquals(12_000L, shown().durationMs); assertTrue(shown().estimated); controller.stop()
        prefs.speechOutput = VoiceSpeechOutput.SpeechServer
        controller.toggle("m2", hundred); assertEquals(7_000L, shown().durationMs)
    }

    @Test fun `text that is still being written raises the length in steps`() {
        val lengths = mutableListOf<Long>()
        for (letters in 10..2_000 step 10) { controller.readReplyUpdate("m1", "a".repeat(letters), complete = false); lengths += shown().durationMs!! }
        controller.readReplyUpdate("m1", "a".repeat(2_000), complete = true); lengths += shown().durationMs!!
        assertEquals(lengths.sorted(), lengths); assertEquals(130_000L, lengths.last()); assertTrue(lengths.distinct().size in 5..25)
    }

    @Test fun `paused before its first sound, it can be moved once audio comes, and its clock starts with the sound`() {
        controller.toggle("m1", hundred); idle(); controller.togglePause(); assertEquals(0L, shown().reachMs)
        hermes.arrive(5); idle(); assertEquals(5_000L, shown().reachMs)
        controller.stop(); controller.toggle("m2", hundred); idle(); controller.togglePause(); controller.togglePause(); assertEquals(0f, shown().speed)
        hermes.arrive(5); HeldAudioTrack.play(1_000); HeldAudioTrack.waitUntil("the sound to be told") { shown().speed == 1f }
    }

    @Test fun `a sound first noticed while Hermes' connection is lost still counts as the start`() {
        controller.toggle("m1", hundred); idle(); hermes.arrive(5); HeldAudioTrack.play(1_000)
        hermes.started!!(); idle(); assertTrue(controller.state is ReadAloudController.State.Playing)
    }

    @Test fun `what isn't said isn't counted, and a Chinese letter takes longer`() {
        assertEquals(3, SpeechLength.letters("**So** #`"))
        assertEquals("See this.".length, SpeechLength.letters("See [this](https://example.com/a/long/path)."))
        assertEquals(SpeechLength.letters("AB"), SpeechLength.letters("A```kotlin\nval x = 1\n```B"))
        assertEquals(6, SpeechLength.letters("\u4f60\u597d"))
    }

    @Test fun `while Hermes still sends, back and forward stay within what has arrived`() {
        reading()
        assertEquals(5_000L, controller.positionMs); assertTrue(replies.now.value.progress!!.estimated)
        replies.skip(forward = true); assertEquals(20_000L, controller.positionMs)
        assertEquals(20_000L, replies.now.value.progress!!.positionMs)
        replies.skip(forward = true); replies.skip(forward = true); assertEquals(40_000L, controller.positionMs)
        replies.skip(forward = false); assertEquals(25_000L, controller.positionMs)
        hermes.whole.complete(true); HeldAudioTrack.waitUntil("the length") { controller.progress?.estimated == false }
        assertEquals(40_000L, replies.now.value.progress!!.durationMs)
        replies.seekTo(39_000); assertEquals(39_000L, controller.positionMs); assertEquals(1, keepers())
        HeldAudioTrack.waitUntil("moved") { hasMoved() }
        HeldAudioTrack.play(1_000); HeldAudioTrack.waitUntil("the end") { controller.state == ReadAloudController.State.Idle }
        assertEquals(ReplyPlayback.Now(), replies.now.value); assertNothingKept()
    }
    private fun hasMoved(): Boolean {
        val speaker: ReplySpeaker = org.robolectric.util.ReflectionHelpers.getField(controller, "speaker")
        return org.robolectric.util.ReflectionHelpers.getField<Long?>(org.robolectric.util.ReflectionHelpers.getField(speaker, "pcm"), "seek") == null
    }

    @Test fun `an answer read while it is written can be moved, and its later words still follow`() {
        controller.readReplyUpdate("m1", "First words", complete = false); idle()
        hermes.arrive(20); HeldAudioTrack.play(18_000); controller.togglePause()
        controller.skip(forward = false); assertEquals(3_000L, controller.positionMs)
        controller.readReplyUpdate("m1", "First words and the last.", complete = true); idle()
        hermes.arrive(5); controller.togglePause()
        controller.skip(forward = true); controller.skip(forward = true); assertEquals(25_000L, controller.positionMs)
        assertTrue(controller.isActive("m1"))
    }

    @Test fun `a pause and a new speed reach the media controls with the position`() {
        reading(); controller.togglePause()
        controller.skip(forward = true); assertEquals(ReplyState.Paused, replies.now.value.state)
        assertEquals(20_000L, replies.now.value.progress!!.positionMs)
        controller.changeSpeed(ReadAloudSpeed.closest(1.5f)); assertEquals(1.5f, replies.now.value.progress!!.speed)
    }

    @Test fun `every way of ending lets go of the audio`() {
        reading(); controller.stop(); assertNothingKept(); assertNull(controller.progress)
        reading(); controller.skip(forward = false); controller.toggle("m2", "Another answer."); idle(); assertNothingKept()
        reading(); hermes.whole.completeExceptionally(java.io.IOException("lost")); idle()
        assertTrue(controller.state is ReadAloudController.State.Failed); assertNull(controller.progress); assertNothingKept()
    }

    @Test fun `after a move back to the start, a failing Hermes isn't replaced by the phone's voice`() {
        reading(); controller.skip(forward = false); assertEquals(0L, controller.positionMs)
        assertTrue(hermes.discard()); assertNothingKept()
    }

    @Test fun `calls and the assistant keep nothing and can't be moved`() {
        val speaker = ReplySpeaker(app) { hermes }
        try {
            speaker.speak("An answer.", VoiceSpeechOutput.Hermes, rate = 1f) {}; idle()
            hermes.arrive(20); HeldAudioTrack.play(5_000)
            assertTrue(Thread.getAllStackTraces().keys.any { it.name == "conduit-pcm-player" }); assertNothingKept()
            assertNull(speaker.progress); speaker.seekTo(0); speaker.skip(forward = false)
            HeldAudioTrack.play(1_000) // Straight on.

            // Nor in Read Aloud, once it has taken the reply over, until it reads one of its own.
            assertTrue(controller.adopt("m1", "An answer.", speaker)); controller.togglePauseIfPreparing()
            assertNull(controller.progress); assertNull(replies.now.value.progress); controller.skip(forward = false)
            assertTrue(controller.handBack { _, _, given -> given === speaker }); assertTrue(speaker.isSpeaking); assertNothingKept()
            assertTrue(controller.adopt("m1", "An answer.", speaker))
            reading(); assertEquals(40_000L, controller.reachMs); assertTrue(keepers() > 0)
        } finally { speaker.shutdown() }
    }

    @Test fun `one-shot audio moves in its own player`() {
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(60_000, 0) }
        val asked = CompletableDeferred<ByteArray>()
        val slow = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String) = ""
            override suspend fun speak(text: String) = asked.await()
        }
        controller.toggle("m1", "A long answer.", from = slow); idle()
        shown().run { assertEquals(1_000L, durationMs); assertTrue(estimated); assertEquals(0L, reachMs) }
        asked.complete(byteArrayOf(1, 2, 3, 4)); idle()
        shown().run { assertEquals(60_000L, durationMs); assertFalse(estimated); assertEquals(60_000L, reachMs) }
        controller.togglePause(); controller.skip(forward = true); idle(); assertEquals(15_000L, controller.positionMs)
        controller.seekTo(50_000); idle(); controller.skip(forward = true); idle(); assertEquals(60_000L, controller.positionMs)
        controller.skip(forward = false); idle(); assertEquals(45_000L, controller.positionMs)
        assertTrue(controller.isPaused)
    }

    @Test fun `one-shot audio of an unknown length keeps the estimate`() {
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(-1, 0) }
        val oneShot = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String) = ""
            override suspend fun speak(text: String) = byteArrayOf(1, 2, 3, 4)
        }
        controller.toggle("m1", hundred, from = oneShot); controller.togglePause(); idle()
        shown().run { assertEquals(7_000L, durationMs); assertTrue(estimated); assertEquals(0L, reachMs) }
        val speaker: ReplySpeaker = org.robolectric.util.ReflectionHelpers.getField(controller, "speaker")
        shadowOf(org.robolectric.util.ReflectionHelpers.getField<android.media.MediaPlayer>(speaker, "player")).setCurrentPosition(3_000)
        controller.seekTo(5_000); idle(); assertEquals(3_000L, controller.positionMs)
    }

    @Test fun `the phone's voice moves by the sentence`() {
        prefs.speechOutput = VoiceSpeechOutput.OnDevice
        controller.toggle("m1", "One here. Two here. Three here."); assertTrue(shown().bySentence); idle()
        val voice = controller.startPhoneVoice()
        fun spoken() = voice.lastSpokenText
        assertTrue(replies.now.value.progress!!.bySentence); assertNull(replies.now.value.progress!!.durationMs)
        assertEquals("One here.", spoken())
        controller.skip(forward = true); assertEquals("Two here.", spoken())
        controller.skip(forward = true); assertEquals("Three here.", spoken())
        controller.skip(forward = false); assertEquals("Two here.", spoken())
        controller.togglePause(); controller.skip(forward = false); assertEquals("Two here.", spoken())
        controller.togglePause(); assertEquals("One here.", spoken())
        controller.skip(forward = false); assertEquals("One here.", spoken()); assertTrue(controller.isActive("m1"))
        repeat(3) { controller.skip(forward = true) }; idle(); assertEquals(ReadAloudController.State.Idle, controller.state)
    }
}

/** The fake voice would say everything at once: this one stays on its sentence. */
internal fun ReadAloudController.startPhoneVoice(): ShadowTextToSpeech {
    val voice = ShadowTextToSpeech.getLastTextToSpeechInstance()
    togglePause(); shadowOf(voice).onInitListener.onInit(TextToSpeech.SUCCESS); shadowOf(Looper.getMainLooper()).idle()
    voice.setOnUtteranceProgressListener(null); togglePause()
    return shadowOf(voice)
}
